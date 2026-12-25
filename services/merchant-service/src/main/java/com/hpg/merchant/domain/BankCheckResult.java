package com.hpg.merchant.domain;

/**
 * Outcome of a bank account check.
 *
 * @param registeredName the name the bank holds for the account (null if the account was not found)
 * @param reference      the bank's reference for the check, for disputes and support
 */
public record BankCheckResult(BankCheckStatus status, String registeredName, String reference, String message) {
}
