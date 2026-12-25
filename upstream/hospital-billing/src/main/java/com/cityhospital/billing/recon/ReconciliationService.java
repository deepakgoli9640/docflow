package com.cityhospital.billing.recon;

import com.cityhospital.billing.bill.Bill;
import com.cityhospital.billing.bill.BillRepository;
import com.cityhospital.billing.bill.BillService;
import com.cityhospital.billing.bill.BillStatus;
import com.cityhospital.billing.config.BillingProperties;
import com.cityhospital.billing.hpg.HpgApi;
import com.cityhospital.billing.hpg.HpgResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The hospital's own end-of-day check: does every payment HPG has for us match a bill, with the same
 * amount and a consistent status? HPG is the source of truth for money; where its state is final the
 * bill is corrected automatically, everything else is listed for a person to look at.
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);
    private static final Set<String> HPG_FINAL = Set.of("CAPTURED", "FAILED", "EXPIRED", "CANCELLED");

    private final HpgApi hpg;
    private final BillRepository bills;
    private final BillService billService;
    private final ReconRepository recon;
    private final BillingProperties properties;
    private final Clock clock;

    public ReconciliationService(HpgApi hpg, BillRepository bills, BillService billService, ReconRepository recon,
            BillingProperties properties, Clock clock) {
        this.hpg = hpg;
        this.bills = bills;
        this.billService = billService;
        this.recon = recon;
        this.properties = properties;
        this.clock = clock;
    }

    /** Every night at 02:15 hospital time, for the previous day. */
    @Scheduled(cron = "0 15 2 * * *", zone = "${billing.zone}")
    public void nightly() {
        LocalDate yesterday = LocalDate.now(clock.withZone(properties.zone())).minusDays(1);
        run(yesterday.atStartOfDay(properties.zone()).toInstant(),
                yesterday.plusDays(1).atStartOfDay(properties.zone()).toInstant(), "NIGHTLY");
    }

    public UUID lastHours(int hours) {
        Instant now = clock.instant();
        return run(now.minus(Duration.ofHours(hours)), now.plusSeconds(1), "MANUAL");
    }

    public UUID run(Instant from, Instant to, String trigger) {
        UUID runId = UUID.randomUUID();
        recon.start(runId, trigger, from, to, clock.instant());
        int checked = 0, matched = 0, fixed = 0, open = 0;
        String error = null;
        Set<UUID> seen = new HashSet<>();
        try {
            for (int page = 0; ; page++) {
                HpgResponse r = hpg.listPayments(from, to, page, 100);
                if (!r.is2xx()) {
                    throw new IllegalStateException("HPG answered " + r.status() + " " + r.errorCode());
                }
                JsonNode content = r.json().path("content");
                for (JsonNode p : content) {
                    checked++;
                    Result res = check(runId, p, seen);
                    switch (res) {
                        case MATCHED -> matched++;
                        case FIXED -> fixed++;
                        case OPEN -> open++;
                    }
                }
                int totalPages = r.json().path("page").path("totalPages").asInt(r.json().path("totalPages").asInt(1));
                if (content.size() < 100 || page + 1 >= totalPages) {
                    break;
                }
            }
            // Bills that think they have an HPG payment that HPG did not list.
            for (Bill b : bills.createdBetween(from, to)) {
                if (b.hpgPaymentId() != null && !seen.contains(b.hpgPaymentId())) {
                    open++;
                    recon.item(runId, new ReconRepository.Item("MISSING_AT_HPG", b.billNo(), b.hpgPaymentId(),
                            b.status().name(), "not listed", false, "Bill points to a payment HPG did not return"));
                } else if (b.status() == BillStatus.SEND_FAILED) {
                    open++;
                    recon.item(runId, new ReconRepository.Item("NOT_SENT", b.billNo(), null, b.status().name(), "-",
                            false, "Payment request never confirmed by HPG; retry it from the outbox"));
                }
            }
        } catch (RuntimeException e) {
            error = e.getMessage();
            log.warn("Reconciliation {} stopped: {}", runId, error);
        }
        recon.finish(runId, checked, matched, fixed, open, error, clock.instant());
        return runId;
    }

    enum Result { MATCHED, FIXED, OPEN }

    private Result check(UUID runId, JsonNode p, Set<UUID> seen) {
        UUID paymentId = UUID.fromString(p.path("id").asText());
        seen.add(paymentId);
        String ref = p.path("merchantReference").asText();
        String hpgStatus = p.path("status").asText();
        BigDecimal hpgAmount = new BigDecimal(p.path("amount").path("amount").asText("0"));
        Optional<Bill> byPayment = bills.findByPaymentId(paymentId);
        if (byPayment.isEmpty()) {
            Optional<Bill> byNo = bills.findByBillNo(ref);
            if (byNo.isEmpty()) {
                recon.item(runId, new ReconRepository.Item("UNKNOWN_PAYMENT", ref, paymentId, "no bill", hpgStatus, false,
                        "HPG has a payment for a reference billing never issued (created outside billing?)"));
                return Result.OPEN;
            }
            Bill b = byNo.get();
            if (b.hpgPaymentId() == null) {
                // We never learned HPG's answer (timeout, then gave up). Link it now.
                billService.applyPayment(b.id(), paymentId, hpgStatus, null, p.path("checkoutUrl").asText(null),
                        "RECONCILIATION", "found at HPG during reconciliation; linked");
                recon.item(runId, new ReconRepository.Item("UNLINKED", b.billNo(), paymentId, b.status().name(), hpgStatus,
                        true, "HPG had the payment but billing never got the answer; linked it"));
                return Result.FIXED;
            }
            if ("CAPTURED".equals(hpgStatus)) {
                recon.item(runId, new ReconRepository.Item("EXTRA_PAYMENT", b.billNo(), paymentId,
                        "bill uses " + b.hpgPaymentId(), hpgStatus, false,
                        "A second payment for this bill was captured: the patient may have paid twice"));
                return Result.OPEN;
            }
            return Result.MATCHED; // an earlier, unpaid attempt for this bill
        }
        Bill b = byPayment.get();
        if (b.amount().compareTo(hpgAmount) != 0) {
            recon.item(runId, new ReconRepository.Item("AMOUNT_MISMATCH", b.billNo(), paymentId, b.amount().toPlainString(),
                    hpgAmount.toPlainString(), false, "Amounts differ"));
            return Result.OPEN;
        }
        BillStatus expected = BillStatus.fromHpgPayment(hpgStatus);
        boolean consistent = expected == BillStatus.PAID ? b.status().isPaid() : b.status() == expected;
        if (consistent) {
            return Result.MATCHED;
        }
        if (HPG_FINAL.contains(hpgStatus)) {
            BillStatus before = b.status();
            billService.applyPayment(b.id(), paymentId, hpgStatus, null, null, "RECONCILIATION",
                    "corrected by reconciliation");
            recon.item(runId, new ReconRepository.Item("STATUS_MISMATCH", b.billNo(), paymentId, before.name(), hpgStatus,
                    true, "Bill corrected to HPG's final status"));
            return Result.FIXED;
        }
        recon.item(runId, new ReconRepository.Item("STATUS_MISMATCH", b.billNo(), paymentId, b.status().name(), hpgStatus,
                false, "HPG's payment is not final yet; check again later"));
        return Result.OPEN;
    }
}
