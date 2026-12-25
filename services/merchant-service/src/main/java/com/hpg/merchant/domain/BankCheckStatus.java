package com.hpg.merchant.domain;

/** Result of the bank account check ("penny drop") run when KYC is submitted. */
public enum BankCheckStatus {
    /** The account exists and the bank's name for it matches the hospital's legal name. */
    VERIFIED,
    /** The account exists but belongs to someone else (or the names differ too much). */
    NAME_MISMATCH,
    /** The bank could not credit the account: wrong number, closed account or wrong IFSC. */
    FAILED
}
