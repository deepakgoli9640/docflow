package com.cityhospital.billing.sync;

import com.cityhospital.billing.bill.Bill;
import com.cityhospital.billing.bill.BillRepository;
import com.cityhospital.billing.bill.BillService;
import com.cityhospital.billing.bill.Refund;
import com.cityhospital.billing.config.BillingProperties;
import com.cityhospital.billing.hpg.HpgApi;
import com.cityhospital.billing.hpg.HpgCallException;
import com.cityhospital.billing.hpg.HpgResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * Webhooks are the fast path, polling is the safety net: a webhook can be late, lost, or not sent at all
 * (HPG's notification service down, our endpoint unreachable). Every bill we have not heard about for a
 * while is asked about directly, so the billing system converges on HPG's state either way.
 */
@Component
public class StatusPoller {

    private static final Logger log = LoggerFactory.getLogger(StatusPoller.class);

    private final BillRepository bills;
    private final BillService billService;
    private final HpgApi hpg;
    private final BillingProperties properties;
    private final Clock clock;

    public StatusPoller(BillRepository bills, BillService billService, HpgApi hpg, BillingProperties properties, Clock clock) {
        this.bills = bills;
        this.billService = billService;
        this.hpg = hpg;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${billing.sync.interval}", initialDelay = 10_000)
    public void pollStale() {
        Instant before = clock.instant().minus(properties.sync().staleAfter());
        try {
            for (Bill b : bills.staleAwaiting(before, properties.sync().batchSize())) {
                syncBill(b, "POLL");
            }
            for (Refund r : bills.staleProcessingRefunds(before, properties.sync().batchSize())) {
                syncRefund(r);
            }
        } catch (HpgCallException e) {
            log.debug("Polling skipped: {}", e.getMessage());
        }
    }

    /** Ask HPG about one bill now (also used by the patient's return page and the "Check with HPG" button). */
    public String syncBill(Bill b, String source) {
        if (b.hpgPaymentId() == null) {
            return "Not at HPG yet";
        }
        HpgResponse r = hpg.getPayment(b.hpgPaymentId());
        bills.markSynced(b.id(), clock.instant());
        if (!r.is2xx()) {
            return "HPG answered " + r.status() + " " + r.errorCode();
        }
        JsonNode p = r.json();
        BillService.Applied a = billService.applyPayment(b.id(), b.hpgPaymentId(), p.path("status").asText(), null,
                p.path("checkoutUrl").asText(null), source, "asked HPG directly");
        return "HPG says " + p.path("status").asText() + (a == BillService.Applied.APPLIED ? " (bill updated)" : " (no change)");
    }

    private void syncRefund(Refund r) {
        HpgResponse res = hpg.getRefund(r.hpgRefundId());
        if (!res.is2xx()) {
            bills.touchRefund(r.id(), clock.instant());
            return;
        }
        JsonNode j = res.json();
        if (billService.applyRefund(r.id(), UUID.fromString(j.path("id").asText()), j.path("status").asText(), null,
                j.path("failureReason").asText(null), "POLL") == BillService.Applied.UNCHANGED) {
            bills.touchRefund(r.id(), clock.instant());
        }
    }
}
