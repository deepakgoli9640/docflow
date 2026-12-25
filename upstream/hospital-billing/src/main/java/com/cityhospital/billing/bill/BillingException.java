package com.cityhospital.billing.bill;

/** A rule of the billing desk was broken (shown to the user as is). */
public class BillingException extends RuntimeException {
    public BillingException(String message) {
        super(message);
    }
}
