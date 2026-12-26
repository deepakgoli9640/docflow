package com.cityhospital.billing.his;

import com.cityhospital.billing.his.Model.Shift;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Cashier shifts and the figures of the day-end report (plain SQL, one query per figure). */
@Repository
public class ShiftRepository {

    private static final RowMapper<Shift> SHIFT = (rs, i) -> new Shift(rs.getObject("id", UUID.class),
            rs.getString("shift_no"), rs.getString("cashier"), rs.getString("counter"), rs.getBigDecimal("opening_float"),
            instant(rs, "opened_at"), rs.getString("status"), instant(rs, "closed_at"), rs.getString("denominations"),
            rs.getBigDecimal("declared_cash"), rs.getBigDecimal("declared_card"), rs.getBigDecimal("declared_upi"),
            rs.getBigDecimal("expected_cash"), rs.getBigDecimal("expected_card"), rs.getBigDecimal("expected_upi"),
            rs.getBigDecimal("variance"), rs.getString("close_remarks"), rs.getString("verified_by"),
            instant(rs, "verified_at"), rs.getString("deposit_ref"), rs.getString("verify_remarks"));

    private final JdbcTemplate jdbc;

    public ShiftRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void open(Shift s) {
        jdbc.update("INSERT INTO cashier_shifts (id, shift_no, cashier, counter, opening_float, opened_at, status) "
                        + "VALUES (?,?,?,?,?,?,'OPEN')", s.id(), s.shiftNo(), s.cashier(), s.counter(), s.openingFloat(),
                ts(s.openedAt()));
    }

    public Optional<Shift> openShift(String cashier) {
        return jdbc.query("SELECT * FROM cashier_shifts WHERE cashier = ? AND status = 'OPEN'", SHIFT, cashier)
                .stream().findFirst();
    }

    /** Taken by every counter receipt: many receipts may share the lock, a close (FOR UPDATE) waits for them. */
    public Optional<Shift> lockOpenShared(String cashier) {
        return jdbc.query("SELECT * FROM cashier_shifts WHERE cashier = ? AND status = 'OPEN' FOR SHARE", SHIFT, cashier)
                .stream().findFirst();
    }

    public Optional<Shift> byNo(String shiftNo) {
        return jdbc.query("SELECT * FROM cashier_shifts WHERE shift_no = ?", SHIFT, shiftNo).stream().findFirst();
    }

    public Optional<Shift> lock(String shiftNo) {
        return jdbc.query("SELECT * FROM cashier_shifts WHERE shift_no = ? FOR UPDATE", SHIFT, shiftNo).stream().findFirst();
    }

    public List<Shift> recent(int limit) {
        return jdbc.query("SELECT * FROM cashier_shifts ORDER BY opened_at DESC LIMIT ?", SHIFT, limit);
    }

    /** Shifts that touch the period: opened in it, or opened before it and not closed before it starts. */
    public List<Shift> during(Instant from, Instant to) {
        return jdbc.query("SELECT * FROM cashier_shifts WHERE opened_at < ? AND (closed_at IS NULL OR closed_at >= ?) "
                + "ORDER BY opened_at", SHIFT, ts(to), ts(from));
    }

    /** Net counter money of a shift by mode: receipts in, refund vouchers out. */
    public BigDecimal net(UUID shiftId, String mode) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN kind = 'REFUND' THEN -amount ELSE amount END), 0) "
                + "FROM receipts WHERE shift_id = ? AND mode = ?", BigDecimal.class, shiftId, mode);
    }

    public List<Model.Receipt> receipts(UUID shiftId) {
        return jdbc.query("SELECT * FROM receipts WHERE shift_id = ? ORDER BY created_at",
                (rs, i) -> new Model.Receipt(rs.getObject("id", UUID.class), rs.getString("receipt_no"),
                        rs.getObject("patient_id", UUID.class), rs.getObject("encounter_id", UUID.class),
                        rs.getObject("invoice_id", UUID.class), rs.getString("kind"), rs.getString("mode"),
                        rs.getBigDecimal("amount"), rs.getObject("bill_id", UUID.class),
                        rs.getObject("refund_id", UUID.class), rs.getString("reference"), rs.getString("created_by"),
                        instant(rs, "created_at"), rs.getObject("shift_id", UUID.class)), shiftId);
    }

    public void close(UUID id, String denominations, BigDecimal cash, BigDecimal card, BigDecimal upi,
            BigDecimal expCash, BigDecimal expCard, BigDecimal expUpi, String remarks, Instant now) {
        jdbc.update("UPDATE cashier_shifts SET status = 'CLOSED', closed_at = ?, denominations = ?, declared_cash = ?, "
                        + "declared_card = ?, declared_upi = ?, expected_cash = ?, expected_card = ?, expected_upi = ?, "
                        + "close_remarks = ? WHERE id = ? AND status = 'OPEN'", ts(now), denominations, cash, card, upi,
                expCash, expCard, expUpi, remarks, id);
    }

    public void verify(UUID id, String by, String depositRef, String remarks, Instant now) {
        jdbc.update("UPDATE cashier_shifts SET status = 'VERIFIED', verified_by = ?, verified_at = ?, deposit_ref = ?, "
                + "verify_remarks = ? WHERE id = ? AND status = 'CLOSED'", by, ts(now), depositRef, remarks, id);
    }

    // ---------------------------------------------------------------- day-end figures

    public record ModeKind(String mode, String kind, int count, BigDecimal amount) {
    }

    public List<ModeKind> collections(Instant from, Instant to) {
        return jdbc.query("SELECT mode, kind, COUNT(*) n, SUM(amount) amt FROM receipts WHERE created_at >= ? AND "
                        + "created_at < ? GROUP BY mode, kind ORDER BY mode, kind",
                (rs, i) -> new ModeKind(rs.getString("mode"), rs.getString("kind"), rs.getInt("n"), rs.getBigDecimal("amt")),
                ts(from), ts(to));
    }

    public record DeptLine(String department, int receipts, BigDecimal collected, BigDecimal refunded) {
    }

    public List<DeptLine> byDepartment(Instant from, Instant to) {
        return jdbc.query("SELECT e.department, COUNT(*) n, "
                        + "COALESCE(SUM(r.amount) FILTER (WHERE r.kind <> 'REFUND'), 0) inn, "
                        + "COALESCE(SUM(r.amount) FILTER (WHERE r.kind = 'REFUND'), 0) outt "
                        + "FROM receipts r JOIN encounters e ON e.id = r.encounter_id "
                        + "WHERE r.created_at >= ? AND r.created_at < ? GROUP BY e.department ORDER BY inn DESC",
                (rs, i) -> new DeptLine(rs.getString("department"), rs.getInt("n"), rs.getBigDecimal("inn"),
                        rs.getBigDecimal("outt")), ts(from), ts(to));
    }

    public record Billed(String type, int count, BigDecimal gross, BigDecimal payer, BigDecimal patient) {
    }

    /** Bills raised in the period (OP and final bills; interim statements are not revenue). */
    public List<Billed> billed(Instant from, Instant to) {
        return jdbc.query("SELECT type, COUNT(*) n, SUM(gross) g, SUM(payer_amount) pa, SUM(patient_amount) pt "
                        + "FROM invoices WHERE type IN ('OP', 'FINAL') AND created_at >= ? AND created_at < ? "
                        + "GROUP BY type ORDER BY type",
                (rs, i) -> new Billed(rs.getString("type"), rs.getInt("n"), rs.getBigDecimal("g"), rs.getBigDecimal("pa"),
                        rs.getBigDecimal("pt")), ts(from), ts(to));
    }

    /** Sum of bill lines of one category (TAX, DISCOUNT, PACKAGE) on the period's OP and final bills. */
    public BigDecimal billedCategory(String category, Instant from, Instant to) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(l.amount), 0) FROM invoice_lines l JOIN invoices i ON i.id = "
                        + "l.invoice_id WHERE i.type IN ('OP', 'FINAL') AND l.category = ? AND i.created_at >= ? "
                        + "AND i.created_at < ?", BigDecimal.class, category, ts(from), ts(to));
    }

    /** Deposits held for patients still admitted (a liability: the hospital holds the patient's money). */
    public BigDecimal depositsHeld() {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN r.kind = 'REFUND' THEN -r.amount ELSE r.amount END), 0) "
                + "FROM receipts r JOIN encounters e ON e.id = r.encounter_id WHERE e.status = 'ADMITTED'", BigDecimal.class);
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }
}
