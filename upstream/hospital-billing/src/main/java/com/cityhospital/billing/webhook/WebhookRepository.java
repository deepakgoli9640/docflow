package com.cityhospital.billing.webhook;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@Repository
public class WebhookRepository {

    public record Delivery(long id, Instant receivedAt, String eventId, String eventType, String result, int httpStatus,
            String detail, String body) {
    }

    private final JdbcTemplate jdbc;

    public WebhookRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true the first time this event id is seen; false for a repeat delivery */
    public boolean markProcessed(String eventId, Instant now) {
        return jdbc.update("INSERT INTO processed_webhook_events (event_id, processed_at) VALUES (?, ?) "
                + "ON CONFLICT (event_id) DO NOTHING", eventId, Timestamp.from(now)) == 1;
    }

    public void log(Instant at, String eventId, String eventType, String result, int httpStatus, String detail, String body) {
        jdbc.update("INSERT INTO webhook_deliveries (received_at, event_id, event_type, result, http_status, detail, body) "
                + "VALUES (?,?,?,?,?,?,?)", Timestamp.from(at), eventId, eventType, result, httpStatus, detail,
                body == null ? null : body.substring(0, Math.min(body.length(), 4000)));
    }

    public List<Delivery> recent(int limit) {
        return jdbc.query("SELECT * FROM webhook_deliveries ORDER BY id DESC LIMIT ?", (rs, i) -> new Delivery(
                rs.getLong("id"), rs.getTimestamp("received_at").toInstant(), rs.getString("event_id"),
                rs.getString("event_type"), rs.getString("result"), rs.getInt("http_status"), rs.getString("detail"),
                rs.getString("body")), limit);
    }

    public List<Delivery> forPayment(String paymentId, int limit) {
        return jdbc.query("SELECT * FROM webhook_deliveries WHERE body LIKE ? ORDER BY id DESC LIMIT ?", (rs, i) -> new Delivery(
                rs.getLong("id"), rs.getTimestamp("received_at").toInstant(), rs.getString("event_id"),
                rs.getString("event_type"), rs.getString("result"), rs.getInt("http_status"), rs.getString("detail"),
                null), "%" + paymentId + "%", limit);
    }
}
