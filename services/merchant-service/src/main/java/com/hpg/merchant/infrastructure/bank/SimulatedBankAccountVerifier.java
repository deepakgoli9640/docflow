package com.hpg.merchant.infrastructure.bank;

import com.hpg.common.crypto.SecureTokens;
import com.hpg.merchant.application.BankAccountVerifier;
import com.hpg.merchant.domain.BankCheckResult;
import com.hpg.merchant.domain.BankCheckStatus;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Stand-in for a real penny-drop API (Razorpay Fund Account Validation, Cashfree, Decentro, ...), so the
 * whole onboarding flow can be tried locally. Like the payment provider simulator, the account number
 * picks the outcome:
 *
 * <ul>
 *   <li>ends in {@code 0000}: the account does not exist, so the ₹1 credit bounces ({@code FAILED});</li>
 *   <li>ends in {@code 1111}: the account is real but belongs to someone else ({@code NAME_MISMATCH} later);</li>
 *   <li>anything else: the bank reports the holder name the hospital typed.</li>
 * </ul>
 *
 * A real implementation would call the provider over HTTPS with a timeout and map its answer the same way.
 */
@Component
public class SimulatedBankAccountVerifier implements BankAccountVerifier {

    static final String OTHER_HOLDER = "RAMESH KUMAR";

    @Override
    public BankCheckResult verify(String accountNumber, String ifsc, String expectedHolderName) {
        String reference = "pd_sim_" + SecureTokens.alphanumeric(14);
        if (accountNumber.endsWith("0000")) {
            return new BankCheckResult(BankCheckStatus.FAILED, null, reference,
                    "Credit of ₹1 to account ending " + last4(accountNumber) + " at " + ifsc
                            + " failed: account does not exist.");
        }
        String bankName = accountNumber.endsWith("1111") ? OTHER_HOLDER
                : expectedHolderName.trim().toUpperCase(Locale.ROOT);
        return new BankCheckResult(BankCheckStatus.VERIFIED, bankName, reference,
                "₹1 credited to account ending " + last4(accountNumber) + "; the bank reports the holder as "
                        + bankName + ".");
    }

    private static String last4(String accountNumber) {
        return accountNumber.substring(accountNumber.length() - 4);
    }
}
