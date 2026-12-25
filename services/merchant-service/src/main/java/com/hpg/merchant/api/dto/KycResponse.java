package com.hpg.merchant.api.dto;

import com.hpg.merchant.domain.BankCheckStatus;
import com.hpg.merchant.domain.BusinessType;
import com.hpg.merchant.domain.MerchantKyc;

import java.time.Instant;
import java.util.UUID;

/**
 * KYC as shown to the hospital (PAN and GSTIN partly masked) or to operations (in full, to compare with the
 * documents). The bank account number is never returned, only its last four digits.
 */
public record KycResponse(
        UUID merchantId,
        MerchantKyc.Status status,
        BusinessType businessType,
        String pan,
        String gstin,
        String registrationNumber,
        Signatory authorisedSignatory,
        BankAccount bankAccount,
        Instant submittedAt,
        Instant reviewedAt,
        String reviewedBy,
        String reviewNote) {

    public record Signatory(String name, String designation) {
    }

    public record BankAccount(String accountHolderName, String accountNumber, String ifsc, BankCheck check) {
    }

    /** What the bank said during the ₹1 check ("penny drop"). */
    public record BankCheck(BankCheckStatus status, String registeredName, String reference, String message) {
    }

    public static KycResponse forMerchant(MerchantKyc k) {
        return of(k, mask(k.getPan(), 5, 1), mask(k.getGstin(), 7, 3), null);
    }

    public static KycResponse forOps(MerchantKyc k) {
        return of(k, k.getPan(), k.getGstin(), k.getReviewedBy());
    }

    private static KycResponse of(MerchantKyc k, String pan, String gstin, String reviewedBy) {
        return new KycResponse(k.getMerchantId(), k.getStatus(), k.getBusinessType(), pan, gstin,
                k.getRegistrationNumber(), new Signatory(k.getSignatoryName(), k.getSignatoryDesignation()),
                new BankAccount(k.getAccountHolderName(), "XXXXXX" + k.getAccountLast4(), k.getIfsc(),
                        new BankCheck(k.getBankCheckStatus(), k.getBankRegisteredName(), k.getBankCheckReference(),
                                k.getBankCheckMessage())),
                k.getSubmittedAt(), k.getReviewedAt(), reviewedBy, k.getReviewNote());
    }

    /** Keeps the first {@code head} and last {@code tail} characters: AAACH1234K becomes AAACH****K. */
    static String mask(String value, int head, int tail) {
        if (value == null) {
            return null;
        }
        return value.substring(0, head) + "*".repeat(value.length() - head - tail) + value.substring(value.length() - tail);
    }
}
