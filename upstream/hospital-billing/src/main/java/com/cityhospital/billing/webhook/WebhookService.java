package com.cityhospital.billing.webhook;

import com.cityhospital.billing.bill.Bill;
import com.cityhospital.billing.bill.BillRepository;
import com.cityhospital.billing.bill.BillService;
import com.cityhospital.billing.bill.Refund;
import com.cityhospital.billing.config.BillingProperties;
import com.cityhospital.billing.hpg.ConnectionStore;
import com.cityhospital.billing.hpg.HpgConnection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Receives HPG's webhooks. Order of checks: signature and age, then de-duplication by event id, then
 * "is this newer than what we know" (sequence), then the change itself, all in one transaction.
 * Answers 2xx quickly for everything it has handled, including duplicates and events it does not need,
 * so HPG stops retrying; answers 401 for anything it cannot trust.
 */
@Service
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);

    public record Outcome(int httpStatus, String result) {
    }

    private final ConnectionStore connections;
    private final WebhookRepository webhooks;
    private final BillRepository bills;
    private final BillService billService;
    private final BillingProperties properties;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();

    public WebhookService(ConnectionStore connections, WebhookRepository webhooks, BillRepository bills,
            BillService billService, BillingProperties properties, TransactionTemplate tx, Clock clock) {
        this.connections = connections;
        this.webhooks = webhooks;
        this.bills = bills;
        this.billService = billService;
        this.properties = properties;
        this.tx = tx;
        this.clock = clock;
    }

    public Outcome receive(String eventIdHeader, String typeHeader, String timestamp, String signature, String body) {
        Instant now = clock.instant();
        Optional<HpgConnection> conn = connections.get();
        if (conn.isEmpty() || conn.get().webhookSecret() == null) {
            // 503: HPG retries later, by when the webhook secret may have been entered.
            return logged(now, eventIdHeader, typeHeader, 503, "NOT_CONFIGURED", "No webhook secret saved yet", body);
        }
        SignatureVerifier.Result check = SignatureVerifier.verify(conn.get().webhookSecret(), timestamp, signature,
                body, now, properties.webhooks().tolerance());
        if (check != SignatureVerifier.Result.OK) {
            log.warn("Rejected webhook {} ({}): {}", eventIdHeader, typeHeader, check);
            return logged(now, eventIdHeader, typeHeader, 401, "REJECTED_" + check, "Signature check: " + check, body);
        }
        JsonNode event;
        try {
            event = json.readTree(body);
        } catch (Exception e) {
            return logged(now, eventIdHeader, typeHeader, 400, "BAD_BODY", "Not JSON", body);
        }
        String eventId = event.path("eventId").asText(eventIdHeader);
        String type = event.path("type").asText(typeHeader);
        Long sequence = event.hasNonNull("sequence") ? event.get("sequence").asLong() : null;
        JsonNode data = event.path("data");
        String[] detail = new String[1];
        String result;
        try {
            result = tx.execute(s -> {
            if (!webhooks.markProcessed(eventId, now)) {
                return "DUPLICATE";
            }
            if (type.startsWith("payment.")) {
                return applyPayment(data, sequence, type, detail);
            }
            if (type.startsWith("refund.")) {
                return applyRefund(data, sequence, type, detail);
            }
            detail[0] = "Not used by billing";
            return "IGNORED";
            });
        } catch (RuntimeException e) {
            // Nothing was committed (not even the de-duplication row): a 500 makes HPG deliver it again.
            log.error("Webhook {} failed", eventId, e);
            return logged(now, eventId, type, 500, "ERROR", e.getClass().getSimpleName(), body);
        }
        return logged(now, eventId, type, 200, result, detail[0], body);
    }

    private String applyPayment(JsonNode data, Long sequence, String type, String[] detail) {
        UUID paymentId = uuid(data.path("paymentId").asText(null));
        Optional<Bill> bill = paymentId == null ? Optional.empty() : bills.findByPaymentId(paymentId);
        if (bill.isEmpty()) {
            bill = bills.findByBillNo(data.path("merchantReference").asText(""));
        }
        if (bill.isEmpty()) {
            detail[0] = "No bill for payment " + paymentId + " (made outside billing?)";
            return "UNKNOWN_PAYMENT";
        }
        BillService.Applied a = billService.applyPayment(bill.get().id(), paymentId, data.path("status").asText(),
                sequence, null, "WEBHOOK", "webhook " + type + (sequence == null ? "" : " #" + sequence));
        detail[0] = bill.get().billNo() + (a == BillService.Applied.STALE
                ? ": older than what we already know (sequence " + sequence + ")" : "");
        return a.name();
    }

    private String applyRefund(JsonNode data, Long sequence, String type, String[] detail) {
        UUID hpgRefundId = uuid(data.path("refundId").asText(null));
        Optional<Refund> refund = hpgRefundId == null ? Optional.empty() : bills.findRefundByHpgId(hpgRefundId);
        if (refund.isEmpty()) {
            detail[0] = "Refund " + hpgRefundId + " not linked yet; the poller will pick it up";
            return "UNKNOWN_REFUND";
        }
        BillService.Applied a = billService.applyRefund(refund.get().id(), hpgRefundId, data.path("status").asText(),
                sequence, data.path("failureReason").asText(null), "WEBHOOK");
        detail[0] = "refund " + refund.get().id();
        return a.name();
    }

    private Outcome logged(Instant now, String eventId, String type, int status, String result, String detail, String body) {
        webhooks.log(now, eventId, type, result, status, detail, body);
        return new Outcome(status, result);
    }

    private static UUID uuid(String s) {
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
