package com.hpg.merchant.api.dto;

import com.hpg.merchant.domain.BusinessType;
import com.hpg.merchant.domain.KycDetails;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.Locale;

/**
 * KYC details of the hospital. Formats follow Indian rules: PAN is 5 letters, 4 digits, 1 letter; a GSTIN is
 * 2 digits of state code + the PAN + 3 more characters; an IFSC is 4 letters, a zero, then 6 characters.
 *
 * @param registrationNumber hospital or clinical establishment registration number from the state authority
 */
public record KycRequest(
        @NotNull BusinessType businessType,
        @NotBlank @Pattern(regexp = "[A-Za-z]{5}[0-9]{4}[A-Za-z]", message = "must be a PAN like AAACH1234K") String pan,
        @Pattern(regexp = "[0-9]{2}[A-Za-z]{5}[0-9]{4}[A-Za-z][1-9A-Za-z][Zz][0-9A-Za-z]",
                message = "must be a GSTIN like 29AAACH1234K1Z5") String gstin,
        @NotBlank @Size(max = 50) String registrationNumber,
        @NotNull @Valid Signatory authorisedSignatory,
        @NotNull @Valid BankAccount bankAccount) {

    public record Signatory(@NotBlank @Size(max = 100) String name, @NotBlank @Size(max = 100) String designation) {
    }

    public record BankAccount(
            @NotBlank @Size(max = 200) String accountHolderName,
            @NotBlank @Pattern(regexp = "[0-9]{9,18}", message = "must be 9 to 18 digits") String accountNumber,
            @NotBlank @Pattern(regexp = "[A-Za-z]{4}0[A-Za-z0-9]{6}", message = "must be an IFSC like HDFC0001234")
            String ifsc) {

        @Override
        public String toString() {
            return "BankAccount[accountHolderName=" + accountHolderName + ", accountNumber=****, ifsc=" + ifsc + "]";
        }
    }

    public KycDetails toDetails() {
        return new KycDetails(businessType, upper(pan), gstin == null || gstin.isBlank() ? null : upper(gstin),
                registrationNumber.trim(), authorisedSignatory.name().trim(), authorisedSignatory.designation().trim(),
                bankAccount.accountHolderName().trim(), bankAccount.accountNumber().trim(), upper(bankAccount.ifsc()));
    }

    private static String upper(String s) {
        return s.trim().toUpperCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return "KycRequest[businessType=" + businessType + ", pan=****, gstin=****, bankAccount=" + bankAccount + "]";
    }
}
