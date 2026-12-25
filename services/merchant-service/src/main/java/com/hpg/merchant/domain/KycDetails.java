package com.hpg.merchant.domain;

/** What a hospital submits for KYC. Values are already validated and normalised (upper case, trimmed). */
public record KycDetails(
        BusinessType businessType,
        String pan,
        String gstin,
        String registrationNumber,
        String signatoryName,
        String signatoryDesignation,
        String accountHolderName,
        String accountNumber,
        String ifsc) {

    public String accountLast4() {
        return accountNumber.substring(accountNumber.length() - 4);
    }
}
