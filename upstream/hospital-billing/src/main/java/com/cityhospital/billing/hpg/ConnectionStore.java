package com.cityhospital.billing.hpg;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ConnectionStore {

    private final JdbcTemplate jdbc;
    private final SecretBox box;
    private final Clock clock;

    public ConnectionStore(JdbcTemplate jdbc, SecretBox box, Clock clock) {
        this.jdbc = jdbc;
        this.box = box;
        this.clock = clock;
    }

    public Optional<HpgConnection> get() {
        return jdbc.query("SELECT base_url, key_id, key_secret_enc, webhook_secret_enc, merchant_id, merchant_name "
                + "FROM hpg_connection WHERE id = 1", (rs, i) -> new HpgConnection(rs.getString(1), rs.getString(2),
                box.decrypt(rs.getString(3)), rs.getString(4) == null ? null : box.decrypt(rs.getString(4)),
                rs.getObject(5, UUID.class), rs.getString(6))).stream().findFirst();
    }

    /** Saves the connection. A blank secret keeps the stored one (the form never shows secrets back). */
    public void save(String baseUrl, String keyId, String keySecret, String webhookSecret) {
        Optional<HpgConnection> current = get();
        String secret = blank(keySecret) ? current.map(HpgConnection::keySecret).orElse(null) : keySecret.trim();
        if (secret == null) {
            throw new IllegalArgumentException("The API key secret is required");
        }
        String hook = blank(webhookSecret) ? current.map(HpgConnection::webhookSecret).orElse(null) : webhookSecret.trim();
        boolean sameKey = current.map(c -> c.keyId().equals(keyId.trim())).orElse(false);
        jdbc.update("""
                INSERT INTO hpg_connection (id, base_url, key_id, key_secret_enc, webhook_secret_enc, updated_at)
                VALUES (1, ?, ?, ?, ?, ?)
                ON CONFLICT (id) DO UPDATE SET base_url = EXCLUDED.base_url, key_id = EXCLUDED.key_id,
                    key_secret_enc = EXCLUDED.key_secret_enc, webhook_secret_enc = EXCLUDED.webhook_secret_enc,
                    updated_at = EXCLUDED.updated_at""",
                stripSlash(baseUrl.trim()), keyId.trim(), box.encrypt(secret), hook == null ? null : box.encrypt(hook),
                Timestamp.from(clock.instant()));
        if (!sameKey) {
            jdbc.update("UPDATE hpg_connection SET merchant_id = NULL, merchant_name = NULL WHERE id = 1");
        }
    }

    public void setMerchant(UUID merchantId, String name) {
        jdbc.update("UPDATE hpg_connection SET merchant_id = ?, merchant_name = ? WHERE id = 1", merchantId, name);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String stripSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
