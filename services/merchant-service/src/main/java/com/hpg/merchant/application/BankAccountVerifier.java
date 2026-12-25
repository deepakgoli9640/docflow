package com.hpg.merchant.application;

import com.hpg.merchant.domain.BankCheckResult;

/**
 * Checks that a bank account exists and asks the bank whose name it is in ("penny drop": the provider
 * credits ₹1 to the account and the bank reports the account holder's name).
 *
 * <p>Implementations only report what the bank said. Whether that name is acceptable for the hospital is
 * decided by {@link KycService} with {@link NameMatcher}.
 */
public interface BankAccountVerifier {

    BankCheckResult verify(String accountNumber, String ifsc, String expectedHolderName);
}
