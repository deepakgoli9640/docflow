package com.cityhospital.billing.bill;

import com.cityhospital.billing.config.BillingProperties;
import com.cityhospital.billing.outbox.Operation;
import com.cityhospital.billing.outbox.OutboundRequest;
import com.cityhospital.billing.outbox.OutboxRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;
import java.util.UUID;

/**
 * Bills and refunds. Every change that must reach HPG writes an outbox row in the same transaction, with
 * an Idempotency-Key generated HERE, once. Retries (automatic or by hand) reuse it; only a genuinely new
 * payment (the patient's earlier one failed or expired) gets a new key.
 */
@Service
public class BillService {

    public enum Applied { APPLIED, UNCHANGED, STALE, OTHER_PAYMENT }

    private final BillRepository bills;
    private final OutboxRepository outbox;
    private final BillingProperties properties;
    private final Clock clock;
    private final ApplicationEventPublisher events;
    private final ObjectMapper json = new ObjectMapper();

    public BillService(BillRepository bills, OutboxRepository outbox, BillingProperties properties, Clock clock,
            ApplicationEventPublisher events) {
        this.events = events;
        this.bills = bills;
        this.outbox = outbox;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional
    public Bill create(NewBill in) {
        Instant now = clock.instant();
        String billNo = "BILL-" + now.atZone(properties.zone()).getYear() + "-" + String.format("%06d", bills.nextBillNumber());
        Bill bill = new Bill(UUID.randomUUID(), billNo, in.patientName().trim(), emptyToNull(in.patientEmail()),
                emptyToNull(in.patientPhone()), in.description().trim(), in.amount().setScale(2, RoundingMode.UNNECESSARY),
                "INR", BillStatus.QUEUED, null, null, null, null, BigDecimal.ZERO.setScale(2), null, null, now, now);
        bills.insert(bill);
        String key = queuePayment(bill, now);
        bills.history(bill.id(), now, null, BillStatus.QUEUED, "USER",
                "Bill created; payment request queued for HPG with Idempotency-Key " + key);
        return bill;
    }

    /** A new payment for a bill whose last one failed, expired or was refused. A NEW key: it is a new payment. */
    @Transactional
    public Bill requestPaymentAgain(String billNo) {
        Bill bill = lockByNo(billNo);
        if (!BillStatus.CAN_REQUEST_AGAIN.contains(bill.status())) {
            throw new BillingException("A new payment can only be requested after the last one failed, expired, was "
                    + "cancelled or was refused. This bill is " + bill.status() + ".");
        }
        if (outbox.hasPending(bill.id(), Operation.CREATE_PAYMENT)) {
            throw new BillingException("A payment request for this bill is already on its way to HPG.");
        }
        Instant now = clock.instant();
        Bill reset = withPayment(bill, BillStatus.QUEUED, null, null, null, null, null);
        bills.update(reset, now);
        String key = queuePayment(bill, now);
        bills.history(bill.id(), now, bill.status(), BillStatus.QUEUED, "USER",
                "New payment requested (previous HPG payment " + bill.hpgPaymentId() + "); new Idempotency-Key " + key);
        return reset;
    }

    @Transactional
    public Refund requestRefund(String billNo, BigDecimal amount, String reason) {
        Bill bill = lockByNo(billNo);
        if (!bill.status().isPaid() || bill.hpgPaymentId() == null) {
            throw new BillingException("Only a paid bill can be refunded. This bill is " + bill.status() + ".");
        }
        if (amount == null || amount.signum() <= 0 || amount.scale() > 2) {
            throw new BillingException("Enter a refund amount above zero with at most 2 decimals.");
        }
        BigDecimal committed = bills.refundsNotFailed(bill.id());
        BigDecimal left = bill.amount().subtract(committed);
        if (amount.compareTo(left) > 0) {
            throw new BillingException("Only " + left.setScale(2) + " INR can still be refunded (refunds already "
                    + "requested or completed: " + committed.setScale(2) + " INR).");
        }
        Instant now = clock.instant();
        Refund refund = new Refund(UUID.randomUUID(), bill.id(), amount.setScale(2, RoundingMode.UNNECESSARY),
                reason.trim(), Refund.REQUESTED, null, null, null, null, now, now);
        bills.insertRefund(refund);
        ObjectNode body = json.createObjectNode();
        body.put("paymentId", bill.hpgPaymentId().toString());
        body.set("amount", money(refund.amount(), bill.currency()));
        body.put("reason", refund.reason());
        String key = UUID.randomUUID().toString();
        outbox.insert(new OutboundRequest(UUID.randomUUID(), bill.id(), refund.id(), Operation.CREATE_REFUND, key,
                body.toString(), OutboundRequest.PENDING, 0, now, null, null, null, now, now, null));
        bills.history(bill.id(), now, bill.status(), bill.status(), "USER",
                "Refund of " + refund.amount() + " INR requested (" + refund.reason() + "); Idempotency-Key " + key);
        return refund;
    }

    /**
     * Applies a payment status reported by HPG (in a create answer, a webhook, a poll or reconciliation).
     * Never moves a paid bill backwards, never lets a stale webhook overwrite a newer one, and never ignores
     * money: a capture is accepted even after the bill looked failed or expired (a late capture).
     */
    @Transactional
    public Applied applyPayment(UUID billId, UUID paymentId, String hpgStatus, Long sequence, String checkoutUrl,
            String source, String note) {
        Bill bill = bills.lock(billId).orElseThrow();
        if (paymentId != null && bill.hpgPaymentId() != null && !paymentId.equals(bill.hpgPaymentId())) {
            if ("CAPTURED".equals(hpgStatus)) {
                bills.history(bill.id(), clock.instant(), bill.status(), bill.status(), source,
                        "ATTENTION: an earlier HPG payment " + paymentId + " for this bill was captured. "
                                + "The patient may have paid twice: check and refund.");
            }
            return Applied.OTHER_PAYMENT;
        }
        if (sequence != null && bill.lastPaymentSequence() != null && sequence <= bill.lastPaymentSequence()) {
            return Applied.STALE;
        }
        BillStatus target = BillStatus.fromHpgPayment(hpgStatus);
        BillStatus next;
        if (bill.status().isPaid()) {
            next = bill.status();                 // only refunds move a paid bill
        } else if (target == BillStatus.PAID) {
            next = BillStatus.PAID;               // money arrived: always accept it
        } else if (isFinalUnpaid(bill.status()) && target == BillStatus.AWAITING_PAYMENT) {
            next = bill.status();                 // no going back from a final state
        } else {
            next = target;
        }
        Instant now = clock.instant();
        Long seq = sequence == null ? bill.lastPaymentSequence() : sequence;
        Bill updated = withPayment(bill, next, paymentId != null ? paymentId : bill.hpgPaymentId(), hpgStatus,
                checkoutUrl != null ? checkoutUrl : bill.checkoutUrl(), seq,
                next == BillStatus.PAID && bill.paidAt() == null ? now : bill.paidAt());
        boolean changed = next != bill.status() || !hpgStatus.equals(bill.hpgPaymentStatus())
                || !Objects.equals(updated.hpgPaymentId(), bill.hpgPaymentId());
        bills.update(updated, now);
        if (changed) {
            bills.history(bill.id(), now, bill.status(), next, source,
                    "HPG payment status " + hpgStatus + (note == null ? "" : ". " + note));
        }
        if (next == BillStatus.PAID && !bill.status().isPaid()) {
            events.publishEvent(new MoneyEvents.LinkPaid(bill.id(), updated.hpgPaymentId()));
        } else if (next != bill.status() && isFinalUnpaid(next)) {
            events.publishEvent(new MoneyEvents.LinkClosed(bill.id()));
        }
        return changed ? Applied.APPLIED : Applied.UNCHANGED;
    }

    /** HPG refused the request, or we gave up: the bill shows it and can be retried or re-requested. */
    @Transactional
    public void paymentRequestProblem(UUID billId, BillStatus status, String note) {
        Bill bill = bills.lock(billId).orElseThrow();
        if (bill.hpgPaymentId() != null || bill.status() != BillStatus.QUEUED && bill.status() != BillStatus.SEND_FAILED) {
            return; // HPG already gave us a payment (e.g. via a webhook); keep it
        }
        Instant now = clock.instant();
        bills.update(withPayment(bill, status, null, null, null, null, null), now);
        bills.history(bill.id(), now, bill.status(), status, "HPG_RESPONSE", note);
        events.publishEvent(new MoneyEvents.LinkClosed(bill.id()));
    }

    /** A manual retry of a parked request: the bill is back in the queue (same key). */
    @Transactional
    public void requeued(UUID billId, String key) {
        Bill bill = bills.lock(billId).orElseThrow();
        if (bill.status() == BillStatus.SEND_FAILED) {
            Instant now = clock.instant();
            bills.update(withPayment(bill, BillStatus.QUEUED, null, null, null, null, null), now);
            bills.history(bill.id(), now, bill.status(), BillStatus.QUEUED, "USER",
                    "Retry by hand with the SAME Idempotency-Key " + key + " (HPG may already have the payment)");
        }
    }

    @Transactional
    public Applied applyRefund(UUID refundId, UUID hpgRefundId, String hpgStatus, Long sequence, String failure,
            String source) {
        Refund r = bills.lockRefund(refundId).orElseThrow();
        Bill bill = bills.lock(r.billId()).orElseThrow();
        if (sequence != null && r.lastSequence() != null && sequence <= r.lastSequence()) {
            return Applied.STALE;
        }
        String next = r.isFinal() ? r.status() : Refund.fromHpg(hpgStatus);
        Instant now = clock.instant();
        Refund updated = new Refund(r.id(), r.billId(), r.amount(), r.reason(), next,
                hpgRefundId != null ? hpgRefundId : r.hpgRefundId(), hpgStatus,
                sequence != null ? sequence : r.lastSequence(), failure != null ? failure : r.failure(),
                r.createdAt(), now);
        boolean changed = !next.equals(r.status()) || !hpgStatus.equals(r.hpgStatus())
                || !Objects.equals(updated.hpgRefundId(), r.hpgRefundId());
        bills.updateRefund(updated, now);
        if (changed) {
            BillStatus billNext = bill.status();
            BigDecimal refunded = bills.refundsCompleted(bill.id());
            if (bill.status().isPaid()) {
                billNext = refunded.signum() == 0 ? BillStatus.PAID
                        : refunded.compareTo(bill.amount()) >= 0 ? BillStatus.REFUNDED : BillStatus.PARTIALLY_REFUNDED;
            }
            Bill b2 = new Bill(bill.id(), bill.billNo(), bill.patientName(), bill.patientEmail(), bill.patientPhone(),
                    bill.description(), bill.amount(), bill.currency(), billNext, bill.hpgPaymentId(),
                    bill.hpgPaymentStatus(), bill.checkoutUrl(), bill.lastPaymentSequence(), refunded, bill.paidAt(),
                    bill.lastSyncedAt(), bill.createdAt(), now);
            bills.update(b2, now);
            bills.history(bill.id(), now, bill.status(), billNext, source, "Refund of " + r.amount() + " INR: HPG status "
                    + hpgStatus + (failure == null ? "" : " (" + failure + ")"));
            if (Refund.COMPLETED.equals(next) && !Refund.COMPLETED.equals(r.status())) {
                events.publishEvent(new MoneyEvents.RefundCompleted(r.id(), bill.id()));
            } else if (Refund.FAILED.equals(next) && !Refund.FAILED.equals(r.status())) {
                events.publishEvent(new MoneyEvents.LinkClosed(bill.id()));
            }
        }
        return changed ? Applied.APPLIED : Applied.UNCHANGED;
    }

    @Transactional
    public void refundRequestProblem(UUID refundId, String note) {
        Refund r = bills.lockRefund(refundId).orElseThrow();
        if (r.hpgRefundId() != null || r.isFinal()) {
            return;
        }
        Instant now = clock.instant();
        bills.updateRefund(new Refund(r.id(), r.billId(), r.amount(), r.reason(), Refund.FAILED, null, null, null, note,
                r.createdAt(), now), now);
        Bill bill = bills.find(r.billId()).orElseThrow();
        bills.history(bill.id(), now, bill.status(), bill.status(), "HPG_RESPONSE",
                "Refund of " + r.amount() + " INR not accepted: " + note);
        events.publishEvent(new MoneyEvents.LinkClosed(bill.id()));
    }

    public Bill get(String billNo) {
        return bills.findByBillNo(billNo).orElseThrow(() -> new BillingException("No bill " + billNo));
    }

    private Bill lockByNo(String billNo) {
        Bill b = get(billNo);
        return bills.lock(b.id()).orElseThrow();
    }

    private String queuePayment(Bill bill, Instant now) {
        ObjectNode body = json.createObjectNode();
        body.put("merchantReference", bill.billNo());
        body.set("amount", money(bill.amount(), bill.currency()));
        body.put("description", bill.description());
        ObjectNode customer = body.putObject("customer");
        customer.put("name", bill.patientName());
        if (bill.patientEmail() != null) {
            customer.put("email", bill.patientEmail());
        }
        if (bill.patientPhone() != null) {
            customer.put("phone", bill.patientPhone());
        }
        body.put("returnUrl", properties.publicUrl() + "/payments/return?bill=" + bill.billNo());
        body.put("sendCheckoutLink", true);
        String key = UUID.randomUUID().toString();
        outbox.insert(new OutboundRequest(UUID.randomUUID(), bill.id(), null, Operation.CREATE_PAYMENT, key,
                body.toString(), OutboundRequest.PENDING, 0, now, null, null, null, now, now, null));
        return key;
    }

    private ObjectNode money(BigDecimal amount, String currency) {
        ObjectNode m = json.createObjectNode();
        m.put("amount", amount.setScale(2).toPlainString());
        m.put("currency", currency);
        return m;
    }

    private static boolean isFinalUnpaid(BillStatus s) {
        return s == BillStatus.PAYMENT_FAILED || s == BillStatus.EXPIRED || s == BillStatus.CANCELLED;
    }

    private static Bill withPayment(Bill b, BillStatus status, UUID paymentId, String hpgStatus, String checkoutUrl,
            Long sequence, Instant paidAt) {
        return new Bill(b.id(), b.billNo(), b.patientName(), b.patientEmail(), b.patientPhone(), b.description(),
                b.amount(), b.currency(), status, paymentId, hpgStatus, checkoutUrl, sequence, b.refundedAmount(),
                paidAt, b.lastSyncedAt(), b.createdAt(), b.updatedAt());
    }

    private static String emptyToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    ZoneId zone() {
        return properties.zone();
    }
}
