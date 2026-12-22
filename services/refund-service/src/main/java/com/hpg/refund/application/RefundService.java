package com.hpg.refund.application;

import com.hpg.common.correlation.CorrelationId;
import com.hpg.common.error.BusinessException;
import com.hpg.common.error.NotFoundException;
import com.hpg.common.money.Money;
import com.hpg.refund.domain.InitiatedBy;
import com.hpg.refund.domain.Refund;
import com.hpg.refund.domain.RefundErrorCode;
import com.hpg.refund.domain.RefundStatus;
import com.hpg.refund.domain.RefundablePayment;
import com.hpg.refund.infrastructure.persistence.MerchantReplicaStore;
import com.hpg.refund.infrastructure.persistence.RefundRepository;
import com.hpg.refund.infrastructure.persistence.OpenDisputeStore;
import com.hpg.refund.infrastructure.persistence.RefundablePaymentStore;
import com.hpg.refund.provider.RefundProvider;
import org.slf4j.MDC;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Creating a refund (docs/03-refund-lifecycle.md §7):
 * <ol>
 *   <li>One transaction: idempotency key, validation, atomic reservation, refund row (CREATED), history,
 *       outbox {@code RefundInitiated}.</li>
 *   <li>After commit: the provider call ({@link RefundProcessor#submit}). Never inside the transaction —
 *       a slow provider must not hold database locks, and a rollback cannot undo a refund at the provider.</li>
 * </ol>
 */
@Service
public class RefundService {

    static final String OPERATION = "CREATE_REFUND";

    private final RefundablePaymentStore refundables;
    private final MerchantReplicaStore merchants;
    private final RefundRepository refunds;
    private final RefundTransitions transitions;
    private final IdempotencyService idempotency;
    private final RefundProcessor processor;
    private final RefundProvider provider;
    private final RefundProperties properties;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final OpenDisputeStore disputes;

    public RefundService(RefundablePaymentStore refundables, MerchantReplicaStore merchants, RefundRepository refunds,
            RefundTransitions transitions,
            IdempotencyService idempotency, RefundProcessor processor, RefundProvider provider,
            RefundProperties properties, PlatformTransactionManager txManager, Clock clock, OpenDisputeStore disputes) {
        this.disputes = disputes;
        this.refundables = refundables;
        this.merchants = merchants;
        this.refunds = refunds;
        this.transitions = transitions;
        this.idempotency = idempotency;
        this.processor = processor;
        this.provider = provider;
        this.properties = properties;
        this.tx = new TransactionTemplate(txManager);
        this.clock = clock;
    }

   public RefundResult create(
        CreateRefundCommand command,
        String idempotencyKey,
        Object requestForHash) {

    // 1. Validate idempotency key
    idempotency.requireValidKey(idempotencyKey);

    String hash = idempotency.hash(requestForHash);

    // 2. Check idempotency replay
    var replay = idempotency.findReplay(
            command.merchantId(),
            OPERATION,
            idempotencyKey,
            hash
    );

    if (replay.isPresent()) {
        Refund existing = refunds.findById(
                replay.get().resourceId()
        ).orElseThrow();

        return new RefundResult(
                existing,
                replay.get().responseStatus(),
                true
        );
    }

    // 3. Determine approval requirement from the merchant snapshot.
    BigDecimal threshold = merchants.find(command.merchantId())
            .map(MerchantReplicaStore.MerchantReplica::refundApprovalThreshold)
            .orElse(null);
    boolean approvalRequired = threshold != null
            && command.amount().amount().compareTo(threshold) >= 0;

    // 4. Create refund with appropriate initial status
    Refund refund = tx.execute(status -> {

        Refund newRefund = reserveAndCreate(
                command,
                idempotencyKey,
                hash
        );

        if (approvalRequired) {
            // Through RefundTransitions, so the status history records the hold like every other change.
            transitions.apply(newRefund, RefundStatus.PENDING_APPROVAL,
                    "at or above the approval threshold of " + threshold.toPlainString(), idempotencyKey);
            return refunds.save(newRefund);
        }
        return refunds.save(newRefund);
    });

    // 5. If approval is required, do not submit to processor
    if (approvalRequired) {
        return new RefundResult(
                refund,
                202,
                false
        );
    }

    // 6. Normal refund processing
    Refund submitted = processor.submit(refund.getId());

    return new RefundResult(
            submitted,
            201,
            false
    );
}

    /**
     * OPS approves a refund held at {@link RefundStatus#PENDING_APPROVAL}: it goes back to CREATED (the history
     * row records who approved it) and is sent to the provider after commit, like any new refund. If the provider
     * call does not go through now, the recovery job picks the CREATED refund up.
     */
    public Refund approve(UUID refundId) {
        try {
            tx.executeWithoutResult(status -> {
                Refund r = refunds.findById(refundId).orElseThrow(() ->
                        new NotFoundException(RefundErrorCode.REFUND_NOT_FOUND, "Refund " + refundId + " not found"));
                if (r.getStatus() != RefundStatus.PENDING_APPROVAL) {
                    throw notPendingApproval(r);
                }
                transitions.apply(r, RefundStatus.CREATED, "approved by operations", "ops-approval");
                refunds.saveAndFlush(r);
            });
        } catch (OptimisticLockingFailureException e) {
            // Approved (or changed) by someone else at the same moment.
            throw notPendingApproval(refunds.findById(refundId).orElseThrow());
        }
        return processor.submit(refundId);
    }

    /**
     * OPS rejects a refund held at {@link RefundStatus#PENDING_APPROVAL}: it becomes FAILED with code
     * {@code REJECTED}, its reserved amount is released and {@code RefundFailed} is published. Nothing reaches the
     * provider.
     */
    public Refund reject(UUID refundId, String reason) {
        try {
            return tx.execute(status -> {
                Refund r = refunds.findById(refundId).orElseThrow(() ->
                        new NotFoundException(RefundErrorCode.REFUND_NOT_FOUND, "Refund " + refundId + " not found"));
                if (r.getStatus() != RefundStatus.PENDING_APPROVAL) {
                    throw notPendingApproval(r);
                }
                r.recordFailure("REJECTED", reason);
                transitions.apply(r, RefundStatus.FAILED, "rejected by operations: " + reason, "ops-rejection");
                return refunds.saveAndFlush(r);
            });
        } catch (OptimisticLockingFailureException e) {
            throw notPendingApproval(refunds.findById(refundId).orElseThrow());
        }
    }

    private static BusinessException notPendingApproval(Refund r) {
        return new BusinessException(RefundErrorCode.REFUND_NOT_PENDING_APPROVAL,
                "Refund " + r.getId() + " is " + r.getStatus() + ", not waiting for approval.");
    }

    private Refund reserveAndCreate(CreateRefundCommand c, String key, String hash) {
        Instant now = clock.instant();
        // No replica yet = the snapshot is still on its way; the merchant got a token, so it was active then.
        var merchant = merchants.find(c.merchantId());
        if (merchant.isPresent() && !merchant.get().isActive()) {
            throw new BusinessException(RefundErrorCode.MERCHANT_SUSPENDED,
                    "Refunds are not available while the merchant is " + merchant.get().status().toLowerCase() + ".");
        }
        RefundablePayment payment = refundables.find(c.paymentId(), c.merchantId()).orElseThrow(() ->
                // We cannot tell "never captured" from "capture event not consumed yet": answer retryably.
                new BusinessException(RefundErrorCode.PAYMENT_NOT_YET_REFUNDABLE,
                        "Payment " + c.paymentId() + " is not refundable yet. Refund only payments you have seen "
                                + "as CAPTURED; if it was just captured, retry in a few seconds.",
                        Map.of("retryAfterSeconds", 2)));
        if (disputes.isDisputed(c.paymentId())) {
            throw new BusinessException(RefundErrorCode.PAYMENT_DISPUTED, "Payment " + c.paymentId() + " is under an "
                    + "open dispute. A refund now could pay the patient twice; wait for the dispute's outcome.");
        }
        if (!payment.currency().equals(c.amount().currency())) {
            throw new BusinessException(RefundErrorCode.CURRENCY_MISMATCH, "The payment was made in "
                    + payment.currency() + "; refunds must use the same currency.");
        }
        if (!payment.provider().equals(provider.name())) {
            throw new BusinessException(RefundErrorCode.PROVIDER_MISMATCH, "The payment was processed by "
                    + payment.provider() + ", which this deployment is not configured to refund.");
        }
        java.time.Duration window = merchant.map(m -> java.time.Duration.ofDays(m.refundWindowDays()))
                .orElse(properties.refundWindow());
        if (payment.capturedAt().plus(window).isBefore(now)) {
            throw new BusinessException(RefundErrorCode.REFUND_WINDOW_EXPIRED, "Refunds are accepted for "
                    + window.toDays() + " days after capture.");
        }
        if (!refundables.reserve(c.paymentId(), c.merchantId(), c.amount(), now)) {
            Money remaining = refundables.find(c.paymentId()).orElseThrow().remainingRefundable();
            throw new BusinessException(RefundErrorCode.REFUND_EXCEEDS_CAPTURED_AMOUNT, "Requested "
                    + c.amount() + " but only " + remaining + " remains refundable.",
                    Map.of("remainingRefundable", remaining));
        }
        Refund refund = refunds.save(new Refund(c.paymentId(), c.merchantId(), c.amount(), c.reason(),
                InitiatedBy.MERCHANT, provider.name(), MDC.get(CorrelationId.MDC_KEY)));
        transitions.created(refund, payment, key);
        if (!idempotency.record(c.merchantId(), OPERATION, key, hash, refund.getId(), 201)) {
            // A concurrent request with the same key won the race; roll back our reservation and refund.
            throw new BusinessException(RefundErrorCode.REQUEST_IN_PROGRESS,
                    "A request with this Idempotency-Key is being processed. Retry to get its result.");
        }
        return refund;
    }
}
