package com.cityhospital.billing.outbox;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class OutboxRepository {

    private static final RowMapper<OutboundRequest> REQUEST = OutboxRepository::request;

    private final JdbcTemplate jdbc;

    public OutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(OutboundRequest r) {
        jdbc.update("INSERT INTO hpg_requests (id, bill_id, refund_id, operation, idempotency_key, request_body, status, "
                        + "attempts, next_attempt_at, created_at, updated_at) VALUES (?,?,?,?,?,?,?,0,?,?,?)",
                r.id(), r.billId(), r.refundId(), r.operation().name(), r.idempotencyKey(), r.requestBody(), r.status(),
                ts(r.nextAttemptAt()), ts(r.createdAt()), ts(r.updatedAt()));
    }

    /**
     * Claims the next due request for this dispatcher in one statement. FOR UPDATE SKIP LOCKED lets several
     * dispatchers (threads or app instances) run side by side without taking the same row; the lease keeps
     * the row ours while the HTTP call runs, without holding a database transaction open during it.
     */
    public Optional<OutboundRequest> claimNext(Instant now, Duration lease) {
        return jdbc.query("""
                UPDATE hpg_requests SET lease_until = ?
                WHERE id = (SELECT id FROM hpg_requests
                            WHERE status = 'PENDING' AND next_attempt_at <= ?
                              AND (lease_until IS NULL OR lease_until < ?)
                            ORDER BY next_attempt_at LIMIT 1
                            FOR UPDATE SKIP LOCKED)
                RETURNING *""", REQUEST, ts(now.plus(lease)), ts(now), ts(now)).stream().findFirst();
    }

    public void recordAttempt(Attempt a) {
        jdbc.update("INSERT INTO hpg_request_attempts (request_id, attempt_no, sent_key, started_at, duration_ms, "
                        + "http_status, outcome, replayed, fault, detail) VALUES (?,?,?,?,?,?,?,?,?,?)",
                a.requestId(), a.attemptNo(), a.sentKey(), ts(a.startedAt()), a.durationMs(), a.httpStatus(),
                a.outcome(), a.replayed(), a.fault(), a.detail());
    }

    public void succeeded(UUID id, int attempts, Integer httpStatus, Instant now) {
        jdbc.update("UPDATE hpg_requests SET status = 'SUCCEEDED', attempts = ?, last_http_status = ?, last_error_code = NULL, "
                + "last_error = NULL, lease_until = NULL, updated_at = ?, completed_at = ? WHERE id = ?",
                attempts, httpStatus, ts(now), ts(now), id);
    }

    public void retryLater(UUID id, int attempts, Integer httpStatus, String errorCode, String error, Instant next,
            Instant now) {
        jdbc.update("UPDATE hpg_requests SET attempts = ?, last_http_status = ?, last_error_code = ?, last_error = ?, "
                + "next_attempt_at = ?, lease_until = NULL, updated_at = ? WHERE id = ?",
                attempts, httpStatus, errorCode, error, ts(next), ts(now), id);
    }

    public void failed(UUID id, int attempts, Integer httpStatus, String errorCode, String error, Instant now) {
        jdbc.update("UPDATE hpg_requests SET status = 'FAILED', attempts = ?, last_http_status = ?, last_error_code = ?, "
                + "last_error = ?, lease_until = NULL, updated_at = ?, completed_at = ? WHERE id = ?",
                attempts, httpStatus, errorCode, error, ts(now), ts(now), id);
    }

    /** Manual retry of a FAILED request: back to PENDING with the SAME key. Returns false if not FAILED. */
    public boolean retryNow(UUID id, Instant now) {
        return jdbc.update("UPDATE hpg_requests SET status = 'PENDING', attempts = 0, next_attempt_at = ?, "
                + "completed_at = NULL, updated_at = ? WHERE id = ? AND status = 'FAILED'", ts(now), ts(now), id) == 1;
    }

    public Optional<OutboundRequest> find(UUID id) {
        return jdbc.query("SELECT * FROM hpg_requests WHERE id = ?", REQUEST, id).stream().findFirst();
    }

    public boolean hasPending(UUID billId, Operation op) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM hpg_requests WHERE bill_id = ? "
                + "AND operation = ? AND status = 'PENDING')", Boolean.class, billId, op.name()));
    }

    public List<OutboundRequest> forBill(UUID billId) {
        return jdbc.query("SELECT * FROM hpg_requests WHERE bill_id = ? ORDER BY created_at", REQUEST, billId);
    }

    public List<OutboundRequest> recent(String status, int limit) {
        return jdbc.query("SELECT * FROM hpg_requests WHERE (?::text IS NULL OR status = ?) ORDER BY created_at DESC LIMIT ?",
                REQUEST, status, status, limit);
    }

    public List<Attempt> attempts(UUID requestId) {
        return jdbc.query("SELECT * FROM hpg_request_attempts WHERE request_id = ? ORDER BY id", (rs, i) -> new Attempt(
                rs.getObject("request_id", UUID.class), rs.getInt("attempt_no"), rs.getString("sent_key"),
                rs.getTimestamp("started_at").toInstant(), rs.getLong("duration_ms"), (Integer) rs.getObject("http_status"),
                rs.getString("outcome"), rs.getBoolean("replayed"), rs.getString("fault"), rs.getString("detail")), requestId);
    }

    public Map<String, Long> countByStatus() {
        Map<String, Long> m = new java.util.LinkedHashMap<>();
        jdbc.query("SELECT status, count(*) FROM hpg_requests GROUP BY status", rs -> {
            m.put(rs.getString(1), rs.getLong(2));
        });
        return m;
    }

    private static OutboundRequest request(ResultSet rs, int i) throws SQLException {
        return new OutboundRequest(rs.getObject("id", UUID.class), rs.getObject("bill_id", UUID.class),
                rs.getObject("refund_id", UUID.class), Operation.valueOf(rs.getString("operation")),
                rs.getString("idempotency_key"), rs.getString("request_body"), rs.getString("status"),
                rs.getInt("attempts"), instant(rs, "next_attempt_at"), (Integer) rs.getObject("last_http_status"),
                rs.getString("last_error_code"), rs.getString("last_error"), instant(rs, "created_at"),
                instant(rs, "updated_at"), instant(rs, "completed_at"));
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }
}
