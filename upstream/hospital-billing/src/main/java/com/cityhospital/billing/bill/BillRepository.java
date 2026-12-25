package com.cityhospital.billing.bill;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class BillRepository {

    private static final String COLUMNS = "id, bill_no, patient_name, patient_email, patient_phone, description, amount, "
            + "currency, status, hpg_payment_id, hpg_payment_status, checkout_url, last_payment_sequence, "
            + "refunded_amount, paid_at, last_synced_at, created_at, updated_at";

    private static final RowMapper<Bill> BILL = BillRepository::bill;
    private static final RowMapper<Refund> REFUND = (rs, i) -> new Refund(rs.getObject("id", UUID.class),
            rs.getObject("bill_id", UUID.class), rs.getBigDecimal("amount"), rs.getString("reason"),
            rs.getString("status"), rs.getObject("hpg_refund_id", UUID.class), rs.getString("hpg_status"),
            (Long) rs.getObject("last_sequence"), rs.getString("failure"), instant(rs, "created_at"),
            instant(rs, "updated_at"));

    private final JdbcTemplate jdbc;

    public BillRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long nextBillNumber() {
        return jdbc.queryForObject("SELECT nextval('bill_no_seq')", Long.class);
    }

    public void insert(Bill b) {
        jdbc.update("INSERT INTO bills (id, bill_no, patient_name, patient_email, patient_phone, description, amount, "
                        + "currency, status, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                b.id(), b.billNo(), b.patientName(), b.patientEmail(), b.patientPhone(), b.description(), b.amount(),
                b.currency(), b.status().name(), ts(b.createdAt()), ts(b.updatedAt()));
    }

    public Optional<Bill> find(UUID id) {
        return one("SELECT " + COLUMNS + " FROM bills WHERE id = ?", id);
    }

    public Optional<Bill> findByBillNo(String billNo) {
        return one("SELECT " + COLUMNS + " FROM bills WHERE bill_no = ?", billNo);
    }

    public Optional<Bill> findByPaymentId(UUID paymentId) {
        return one("SELECT " + COLUMNS + " FROM bills WHERE hpg_payment_id = ?", paymentId);
    }

    /** Row lock: webhooks, polling, the dispatcher and the desk may touch the same bill at once. */
    public Optional<Bill> lock(UUID id) {
        return one("SELECT " + COLUMNS + " FROM bills WHERE id = ? FOR UPDATE", id);
    }

    public List<Bill> list(BillStatus status, String search, int limit) {
        String like = search == null || search.isBlank() ? null : "%" + search.trim().toLowerCase() + "%";
        return jdbc.query("SELECT " + COLUMNS + " FROM bills WHERE (?::text IS NULL OR status = ?) "
                        + "AND (?::text IS NULL OR lower(bill_no) LIKE ? OR lower(patient_name) LIKE ?) "
                        + "ORDER BY created_at DESC LIMIT ?", BILL,
                status == null ? null : status.name(), status == null ? null : status.name(), like, like, like, limit);
    }

    /** Bills waiting on HPG that we have not heard about recently (webhooks can be late or lost). */
    public List<Bill> staleAwaiting(Instant before, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM bills WHERE status = 'AWAITING_PAYMENT' "
                + "AND hpg_payment_id IS NOT NULL AND COALESCE(last_synced_at, updated_at) < ? "
                + "ORDER BY COALESCE(last_synced_at, updated_at) LIMIT ?", BILL, ts(before), limit);
    }

    public List<Bill> createdBetween(Instant from, Instant to) {
        return jdbc.query("SELECT " + COLUMNS + " FROM bills WHERE created_at >= ? AND created_at < ?", BILL,
                ts(from), ts(to));
    }

    public void update(Bill b, Instant now) {
        jdbc.update("UPDATE bills SET status = ?, hpg_payment_id = ?, hpg_payment_status = ?, checkout_url = ?, "
                        + "last_payment_sequence = ?, refunded_amount = ?, paid_at = ?, updated_at = ? WHERE id = ?",
                b.status().name(), b.hpgPaymentId(), b.hpgPaymentStatus(), b.checkoutUrl(), b.lastPaymentSequence(),
                b.refundedAmount(), ts(b.paidAt()), ts(now), b.id());
    }

    public void markSynced(UUID id, Instant now) {
        jdbc.update("UPDATE bills SET last_synced_at = ? WHERE id = ?", ts(now), id);
    }

    public void history(UUID billId, Instant at, BillStatus from, BillStatus to, String source, String note) {
        jdbc.update("INSERT INTO bill_history (bill_id, at, from_status, to_status, source, note) VALUES (?,?,?,?,?,?)",
                billId, ts(at), from == null ? null : from.name(), to.name(), source, note);
    }

    public List<HistoryEntry> history(UUID billId) {
        return jdbc.query("SELECT at, from_status, to_status, source, note FROM bill_history WHERE bill_id = ? ORDER BY id",
                (rs, i) -> new HistoryEntry(instant(rs, "at"), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5)), billId);
    }

    public Map<String, Long> countByStatus() {
        Map<String, Long> m = new java.util.LinkedHashMap<>();
        jdbc.query("SELECT status, count(*) FROM bills GROUP BY status", rs -> {
            m.put(rs.getString(1), rs.getLong(2));
        });
        return m;
    }

    // ---- refunds

    public void insertRefund(Refund r) {
        jdbc.update("INSERT INTO refunds (id, bill_id, amount, reason, status, created_at, updated_at) VALUES (?,?,?,?,?,?,?)",
                r.id(), r.billId(), r.amount(), r.reason(), r.status(), ts(r.createdAt()), ts(r.updatedAt()));
    }

    public Optional<Refund> findRefund(UUID id) {
        return jdbc.query("SELECT * FROM refunds WHERE id = ?", REFUND, id).stream().findFirst();
    }

    public Optional<Refund> findRefundByHpgId(UUID hpgRefundId) {
        return jdbc.query("SELECT * FROM refunds WHERE hpg_refund_id = ?", REFUND, hpgRefundId).stream().findFirst();
    }

    public Optional<Refund> lockRefund(UUID id) {
        return jdbc.query("SELECT * FROM refunds WHERE id = ? FOR UPDATE", REFUND, id).stream().findFirst();
    }

    public List<Refund> refunds(UUID billId) {
        return jdbc.query("SELECT * FROM refunds WHERE bill_id = ? ORDER BY created_at", REFUND, billId);
    }

    public List<Refund> staleProcessingRefunds(Instant before, int limit) {
        return jdbc.query("SELECT * FROM refunds WHERE status = 'PROCESSING' AND hpg_refund_id IS NOT NULL "
                + "AND updated_at < ? ORDER BY updated_at LIMIT ?", REFUND, ts(before), limit);
    }

    public void updateRefund(Refund r, Instant now) {
        jdbc.update("UPDATE refunds SET status = ?, hpg_refund_id = ?, hpg_status = ?, last_sequence = ?, failure = ?, "
                        + "updated_at = ? WHERE id = ?", r.status(), r.hpgRefundId(), r.hpgStatus(), r.lastSequence(),
                r.failure(), ts(now), r.id());
    }

    public void touchRefund(UUID id, Instant now) {
        jdbc.update("UPDATE refunds SET updated_at = ? WHERE id = ?", ts(now), id);
    }

    /** Amount promised or paid back: every refund that has not failed. */
    public BigDecimal refundsNotFailed(UUID billId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM refunds WHERE bill_id = ? AND status <> 'FAILED'",
                BigDecimal.class, billId);
    }

    public BigDecimal refundsCompleted(UUID billId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM refunds WHERE bill_id = ? AND status = 'COMPLETED'",
                BigDecimal.class, billId);
    }

    private Optional<Bill> one(String sql, Object arg) {
        return jdbc.query(sql, BILL, arg).stream().findFirst();
    }

    private static Bill bill(ResultSet rs, int i) throws SQLException {
        return new Bill(rs.getObject("id", UUID.class), rs.getString("bill_no"), rs.getString("patient_name"),
                rs.getString("patient_email"), rs.getString("patient_phone"), rs.getString("description"),
                rs.getBigDecimal("amount"), rs.getString("currency"), BillStatus.valueOf(rs.getString("status")),
                rs.getObject("hpg_payment_id", UUID.class), rs.getString("hpg_payment_status"),
                rs.getString("checkout_url"), (Long) rs.getObject("last_payment_sequence"),
                rs.getBigDecimal("refunded_amount"), instant(rs, "paid_at"), instant(rs, "last_synced_at"),
                instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }
}
