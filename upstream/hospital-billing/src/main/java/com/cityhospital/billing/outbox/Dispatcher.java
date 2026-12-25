package com.cityhospital.billing.outbox;

import com.cityhospital.billing.bill.BillService;
import com.cityhospital.billing.bill.BillStatus;
import com.cityhospital.billing.config.BillingProperties;
import com.cityhospital.billing.fault.Fault;
import com.cityhospital.billing.fault.FaultSwitches;
import com.cityhospital.billing.hpg.HpgApi;
import com.cityhospital.billing.hpg.HpgCallException;
import com.cityhospital.billing.hpg.HpgResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.random.RandomGenerator;

/**
 * Sends the outbox to HPG. Runs every few seconds and right after a bill or refund is saved.
 *
 * <p>Per request: claim it (lease), call HPG with the stored Idempotency-Key, then record the outcome:
 * success, retry later (same key, exponential backoff with jitter), link the existing payment, or stop.
 * A timeout is NOT a failure: HPG may have created the payment, so the only safe move is a retry with
 * the same key, which HPG answers from its idempotency store.</p>
 */
@Component
public class Dispatcher {

    private static final Logger log = LoggerFactory.getLogger(Dispatcher.class);

    private final OutboxRepository outbox;
    private final HpgApi hpg;
    private final BillService bills;
    private final FaultSwitches faults;
    private final BillingProperties properties;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final RandomGenerator random = RandomGenerator.getDefault();
    private final ExecutorService kicker = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean running = new AtomicBoolean();

    public Dispatcher(OutboxRepository outbox, HpgApi hpg, BillService bills, FaultSwitches faults,
            BillingProperties properties, TransactionTemplate tx, Clock clock) {
        this.outbox = outbox;
        this.hpg = hpg;
        this.bills = bills;
        this.faults = faults;
        this.properties = properties;
        this.tx = tx;
        this.clock = clock;
    }

    /** Send new work now instead of waiting for the next sweep. */
    public void kick() {
        kicker.execute(this::sweep);
    }

    @Scheduled(fixedDelayString = "${billing.dispatch.interval}", initialDelay = 3000)
    public void sweep() {
        if (!running.compareAndSet(false, true)) {
            return; // the scheduled sweep and a kick never run side by side in one instance
        }
        try {
            for (int i = 0; i < properties.dispatch().batchSize(); i++) {
                Optional<OutboundRequest> next = outbox.claimNext(clock.instant(), properties.dispatch().lease());
                if (next.isEmpty()) {
                    return;
                }
                dispatch(next.get());
            }
        } catch (RuntimeException e) {
            log.error("Outbox sweep failed", e);
        } finally {
            running.set(false);
        }
    }

    /** One HTTP exchange with HPG, as seen by the dispatcher. */
    record Exchange(String sentKey, Instant startedAt, HpgResponse response, HpgCallException error, String fault) {
        long durationMs() {
            return response != null ? response.took().toMillis() : Duration.between(startedAt, Instant.now()).toMillis();
        }
    }

    void dispatch(OutboundRequest req) {
        int attemptNo = req.attempts() + 1;
        String key = req.idempotencyKey();
        String fault = null;
        if (attemptNo > 1 && faults.isOn(Fault.NEW_KEY_ON_RETRY)) {
            key = UUID.randomUUID().toString(); // the bug we are demonstrating: a retry that looks like a new request
            fault = Fault.NEW_KEY_ON_RETRY.name();
        }
        List<Exchange> exchanges = new ArrayList<>();
        if (attemptNo == 1 && faults.isOn(Fault.DOUBLE_SEND)) {
            String k = key;
            CompletableFuture<Exchange> a = CompletableFuture.supplyAsync(() -> exchange(req, k, Fault.DOUBLE_SEND.name()), kicker);
            CompletableFuture<Exchange> b = CompletableFuture.supplyAsync(() -> exchange(req, k, Fault.DOUBLE_SEND.name()), kicker);
            exchanges.add(a.join());
            exchanges.add(b.join());
        } else {
            exchanges.add(exchange(req, key, fault));
        }
        if (attemptNo == 1 && faults.isOn(Fault.LOSE_FIRST_RESPONSE)) {
            Exchange e = exchanges.getFirst();
            if (e.response() != null) {
                exchanges.set(0, new Exchange(e.sentKey(), e.startedAt(), null, new HpgCallException(HpgCallException.Kind.TIMEOUT,
                        "Simulated: HPG answered " + e.response().status() + " but the answer was lost on the way back",
                        null), Fault.LOSE_FIRST_RESPONSE.name()));
            }
        }
        // The best of the answers decides (a double send gives two; one of them is a replay).
        Exchange decisive = exchanges.stream().filter(e -> e.response() != null && e.response().is2xx()).findFirst()
                .orElse(exchanges.getFirst());
        boolean sent = exchanges.stream().anyMatch(e -> e.error() == null
                || e.error().kind() != HpgCallException.Kind.CIRCUIT_OPEN && e.error().kind() != HpgCallException.Kind.NOT_CONNECTED);
        int attempts = sent ? attemptNo : req.attempts();
        Linked linked = fetchExistingIfDuplicate(decisive); // HTTP stays outside the database transaction
        tx.executeWithoutResult(s -> {
            for (Exchange e : exchanges) {
                outbox.recordAttempt(new Attempt(req.id(), attemptNo, e.sentKey(), e.startedAt(), e.durationMs(),
                        e.response() == null ? null : e.response().status(), outcome(e),
                        e.response() != null && e.response().replayed(), e.fault(), detail(e)));
            }
            settle(req, decisive, linked, attempts);
        });
    }

    private Exchange exchange(OutboundRequest req, String key, String fault) {
        Instant started = clock.instant();
        try {
            HpgResponse r = req.operation() == Operation.CREATE_PAYMENT
                    ? hpg.createPayment(key, req.requestBody())
                    : hpg.createRefund(key, req.requestBody());
            return new Exchange(key, started, r, null, fault);
        } catch (HpgCallException e) {
            return new Exchange(key, started, null, e, fault);
        }
    }

    private void settle(OutboundRequest req, Exchange e, Linked linked, int attempts) {
        Instant now = clock.instant();
        if (e.error() != null) {
            String code = e.error().kind().name();
            if (e.error().kind() == HpgCallException.Kind.CIRCUIT_OPEN || e.error().kind() == HpgCallException.Kind.NOT_CONNECTED) {
                outbox.retryLater(req.id(), attempts, null, code, e.error().getMessage(), now.plusSeconds(15), now);
                return; // not an attempt: nothing was sent
            }
            retryOrGiveUp(req, attempts, null, code, e.error().getMessage(), Optional.empty(), now);
            return;
        }
        HpgResponse r = e.response();
        switch (Classifier.classify(r.status(), r.errorCode())) {
            case SUCCESS -> {
                outbox.succeeded(req.id(), attempts, r.status(), now);
                onSuccess(req, r.json(), r.replayed(), null);
            }
            case LINK_EXISTING -> linkExisting(req, r, linked, attempts, now);
            case RETRY -> retryOrGiveUp(req, attempts, r.status(), r.errorCode(), r.detail(), r.retryAfter(), now);
            case REJECTED -> {
                outbox.failed(req.id(), attempts, r.status(), r.errorCode(), r.detail(), now);
                String why = "HPG refused the request: " + r.status() + " " + r.errorCode() + " - " + r.detail();
                if (req.operation() == Operation.CREATE_PAYMENT) {
                    bills.paymentRequestProblem(req.billId(), BillStatus.REQUEST_REJECTED, why);
                } else {
                    bills.refundRequestProblem(req.refundId(), why);
                }
            }
        }
    }

    private void retryOrGiveUp(OutboundRequest req, int attempts, Integer status, String code, String error,
            Optional<Duration> retryAfter, Instant now) {
        if (attempts >= properties.dispatch().maxAttempts()) {
            outbox.failed(req.id(), attempts, status, code, "Gave up after " + attempts + " attempts. Last: " + error, now);
            if (req.operation() == Operation.CREATE_PAYMENT) {
                bills.paymentRequestProblem(req.billId(), BillStatus.SEND_FAILED, "Could not get an answer from HPG after "
                        + attempts + " attempts (" + error + "). HPG may or may not have the payment: retry from the "
                        + "outbox (same Idempotency-Key) or let reconciliation find it.");
            }
            return;
        }
        Duration wait = Backoff.next(attempts, properties.dispatch().baseBackoff(), properties.dispatch().maxBackoff(),
                retryAfter, random);
        outbox.retryLater(req.id(), attempts, status, code, error, now.plus(wait), now);
    }

    /** The live payment HPG named in a 409 DUPLICATE_PAYMENT, fetched before the transaction. */
    record Linked(String existingId, HpgResponse payment, HpgCallException error) {
    }

    private Linked fetchExistingIfDuplicate(Exchange e) {
        if (e.response() == null || Classifier.classify(e.response().status(), e.response().errorCode())
                != Classifier.Decision.LINK_EXISTING) {
            return null;
        }
        String existing = e.response().json().path("existingPaymentId").asText(null);
        if (existing == null) {
            return new Linked(null, null, null);
        }
        try {
            return new Linked(existing, hpg.getPayment(UUID.fromString(existing)), null);
        } catch (HpgCallException ex) {
            return new Linked(existing, null, ex);
        }
    }

    /** 409 DUPLICATE_PAYMENT: HPG names the live payment for this bill; link it instead of failing. */
    private void linkExisting(OutboundRequest req, HpgResponse r, Linked linked, int attempts, Instant now) {
        if (linked == null || linked.existingId() == null) {
            outbox.failed(req.id(), attempts, r.status(), r.errorCode(), r.detail(), now);
            bills.paymentRequestProblem(req.billId(), BillStatus.REQUEST_REJECTED, "HPG: " + r.detail());
            return;
        }
        if (linked.error() != null) {
            retryOrGiveUp(req, attempts, r.status(), r.errorCode(), "Duplicate found but could not fetch it: "
                    + linked.error().getMessage(), Optional.empty(), now);
            return;
        }
        HpgResponse p = linked.payment();
        if (!p.is2xx()) {
            retryOrGiveUp(req, attempts, p.status(), p.errorCode(), p.detail(), Optional.empty(), now);
            return;
        }
        outbox.succeeded(req.id(), attempts, r.status(), now);
        onSuccess(req, p.json(), false, "HPG already had a live payment for this bill (409 DUPLICATE_PAYMENT): "
                + "linked it instead of creating another");
    }

    private void onSuccess(OutboundRequest req, JsonNode body, boolean replayed, String note) {
        String n = note != null ? note : replayed
                ? "HPG replayed its earlier answer (Idempotent-Replayed: true): no duplicate was created"
                : "HPG accepted the request";
        if (req.operation() == Operation.CREATE_PAYMENT) {
            bills.applyPayment(req.billId(), UUID.fromString(body.path("id").asText()), body.path("status").asText(),
                    null, body.path("checkoutUrl").asText(null), "HPG_RESPONSE", n);
        } else {
            bills.applyRefund(req.refundId(), UUID.fromString(body.path("id").asText()), body.path("status").asText(),
                    null, body.path("failureReason").asText(null), "HPG_RESPONSE");
        }
    }

    private static String outcome(Exchange e) {
        if (e.error() != null) {
            return e.error().kind().name();
        }
        return switch (Classifier.classify(e.response().status(), e.response().errorCode())) {
            case SUCCESS -> e.response().replayed() ? "REPLAYED" : "SUCCESS";
            case RETRY -> "RETRYABLE";
            case LINK_EXISTING -> "DUPLICATE";
            case REJECTED -> "REJECTED";
        };
    }

    private static String detail(Exchange e) {
        if (e.error() != null) {
            return e.error().getMessage();
        }
        HpgResponse r = e.response();
        return r.is2xx() ? "HPG answered " + r.status() + (r.replayed() ? " (Idempotent-Replayed: true)" : "")
                : r.status() + " " + r.errorCode() + ": " + r.detail();
    }
}
