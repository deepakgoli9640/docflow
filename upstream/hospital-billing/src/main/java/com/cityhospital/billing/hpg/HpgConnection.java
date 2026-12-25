package com.cityhospital.billing.hpg;

import java.util.UUID;

/** How this hospital connects to HPG: the API key HPG issued at registration and the webhook secret. */
public record HpgConnection(String baseUrl, String keyId, String keySecret, String webhookSecret, UUID merchantId,
        String merchantName) {

    @Override
    public String toString() {
        return "HpgConnection[baseUrl=" + baseUrl + ", keyId=" + keyId + ", keySecret=****, webhookSecret=****]";
    }
}
