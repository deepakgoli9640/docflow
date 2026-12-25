package com.cityhospital.billing.hpg;

import com.cityhospital.billing.config.BillingProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.util.UUID;

/** Settings-page actions: save credentials, test them, register our webhook URL with HPG. */
@Service
public class ConnectionService {

    private final ConnectionStore store;
    private final HpgApi hpg;
    private final HpgHttp http;
    private final BillingProperties properties;

    public ConnectionService(ConnectionStore store, HpgApi hpg, HpgHttp http, BillingProperties properties) {
        this.store = store;
        this.hpg = hpg;
        this.http = http;
        this.properties = properties;
    }

    public void save(String baseUrl, String keyId, String keySecret, String webhookSecret) {
        if (keyId == null || keyId.isBlank()) {
            throw new IllegalArgumentException("The API key id is required");
        }
        store.save(baseUrl == null || baseUrl.isBlank() ? properties.hpgBaseUrl() : baseUrl, keyId, keySecret, webhookSecret);
        http.forgetToken();
    }

    /** Gets a token and reads the hospital's own profile: proves the key works and shows whose it is. */
    public String test() {
        HpgResponse r = hpg.me();
        if (!r.is2xx()) {
            throw new IllegalStateException("HPG answered " + r.status() + " " + r.errorCode() + ": " + r.detail());
        }
        JsonNode me = r.json();
        String name = me.path("legalName").asText(me.path("displayName").asText("?"));
        store.setMerchant(UUID.fromString(me.path("id").asText()), name);
        return "Connected as " + name + " (status " + me.path("status").asText() + ")";
    }

    /** HPG's configuration API replaces the whole configuration, so read it, change one field, write it back. */
    public String registerWebhook() {
        HpgResponse current = hpg.configuration();
        if (!current.is2xx()) {
            throw new IllegalStateException("Cannot read HPG configuration: " + current.status() + " " + current.detail());
        }
        ObjectNode config = (ObjectNode) current.json();
        config.remove("webhookSecretConfigured");
        config.remove("updatedAt");
        config.put("webhookUrl", properties.webhookUrl());
        HpgResponse r = hpg.replaceConfiguration(config.toString());
        if (!r.is2xx()) {
            throw new IllegalStateException("HPG refused the webhook URL: " + r.status() + " " + r.errorCode() + " - "
                    + r.detail());
        }
        return "HPG will send webhooks to " + properties.webhookUrl();
    }
}
