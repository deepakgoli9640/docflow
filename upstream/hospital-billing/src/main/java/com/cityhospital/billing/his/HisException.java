package com.cityhospital.billing.his;

import com.cityhospital.billing.bill.BillingException;

/** A billing-desk rule was broken; the message is shown as is. */
public class HisException extends BillingException {
    public HisException(String message) {
        super(message);
    }
}
