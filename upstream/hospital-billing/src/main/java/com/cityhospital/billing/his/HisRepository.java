package com.cityhospital.billing.his;

import com.cityhospital.billing.his.Model.Charge;
import com.cityhospital.billing.his.Model.Encounter;
import com.cityhospital.billing.his.Model.Invoice;
import com.cityhospital.billing.his.Model.InvoiceLine;
import com.cityhospital.billing.his.Model.Patient;
import com.cityhospital.billing.his.Model.Receipt;
import com.cityhospital.billing.his.Model.ServiceItem;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class HisRepository {

    private static final RowMapper<Patient> PATIENT = (rs, i) -> new Patient(rs.getObject("id", UUID.class),
            rs.getString("uhid"), rs.getString("name"), rs.getString("gender"), date(rs, "date_of_birth"),
            rs.getString("phone"), rs.getString("email"), rs.getString("address"), instant(rs, "created_at"));
    private static final RowMapper<ServiceItem> SERVICE = (rs, i) -> new ServiceItem(rs.getString("code"),
            rs.getString("name"), rs.getString("department"), rs.getString("category"), rs.getString("unit"),
            rs.getBoolean("variable_price"), rs.getBoolean("active"));
    private static final RowMapper<Encounter> ENCOUNTER = (rs, i) -> new Encounter(rs.getObject("id", UUID.class),
            rs.getString("encounter_no"), rs.getObject("patient_id", UUID.class), rs.getString("type"),
            rs.getString("department"), rs.getString("doctor"), rs.getString("room_category"), rs.getString("bed"),
            rs.getString("rate_plan"), rs.getString("status"), instant(rs, "opened_at"), instant(rs, "discharged_at"),
            instant(rs, "updated_at"));
    private static final RowMapper<Charge> CHARGE = (rs, i) -> new Charge(rs.getLong("id"),
            rs.getObject("encounter_id", UUID.class), rs.getString("service_code"), rs.getString("category"),
            rs.getString("description"), rs.getBigDecimal("quantity"), rs.getBigDecimal("unit_rate"),
            rs.getBigDecimal("amount"), date(rs, "service_date"), rs.getString("source"), rs.getString("posted_by"),
            instant(rs, "posted_at"), instant(rs, "cancelled_at"), rs.getString("cancel_reason"));
    private static final RowMapper<Invoice> INVOICE = (rs, i) -> new Invoice(rs.getObject("id", UUID.class),
            rs.getString("invoice_no"), rs.getObject("encounter_id", UUID.class), rs.getString("type"),
            rs.getBigDecimal("gross"), rs.getBigDecimal("deposits_applied"), rs.getBigDecimal("net_payable"),
            rs.getString("status"), rs.getString("created_by"), instant(rs, "created_at"));
    private static final RowMapper<Receipt> RECEIPT = (rs, i) -> new Receipt(rs.getObject("id", UUID.class),
            rs.getString("receipt_no"), rs.getObject("patient_id", UUID.class), rs.getObject("encounter_id", UUID.class),
            rs.getObject("invoice_id", UUID.class), rs.getString("kind"), rs.getString("mode"), rs.getBigDecimal("amount"),
            rs.getObject("bill_id", UUID.class), rs.getObject("refund_id", UUID.class), rs.getString("reference"),
            rs.getString("created_by"), instant(rs, "created_at"));

    private final JdbcTemplate jdbc;

    public HisRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long next(String sequence) {
        return jdbc.queryForObject("SELECT nextval('" + sequence + "')", Long.class);
    }

    // ---------------------------------------------------------------- patients

    public void insert(Patient p) {
        jdbc.update("INSERT INTO patients (id, uhid, name, gender, date_of_birth, phone, email, address, created_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,?)", p.id(), p.uhid(), p.name(), p.gender(),
                p.dateOfBirth() == null ? null : Date.valueOf(p.dateOfBirth()), p.phone(), p.email(), p.address(),
                ts(p.createdAt()));
    }

    public Optional<Patient> patient(UUID id) {
        return jdbc.query("SELECT * FROM patients WHERE id = ?", PATIENT, id).stream().findFirst();
    }

    public Optional<Patient> patientByUhid(String uhid) {
        return jdbc.query("SELECT * FROM patients WHERE uhid = ?", PATIENT, uhid.trim().toUpperCase()).stream().findFirst();
    }

    public List<Patient> searchPatients(String q, int limit) {
        if (q == null || q.isBlank()) {
            return jdbc.query("SELECT * FROM patients ORDER BY created_at DESC LIMIT ?", PATIENT, limit);
        }
        String like = "%" + q.trim().toLowerCase() + "%";
        return jdbc.query("SELECT * FROM patients WHERE lower(uhid) LIKE ? OR lower(name) LIKE ? OR phone LIKE ? "
                + "ORDER BY created_at DESC LIMIT ?", PATIENT, like, like, like, limit);
    }

    public List<Patient> patientsWithPhone(String phone) {
        return jdbc.query("SELECT * FROM patients WHERE phone = ?", PATIENT, phone);
    }

    // ---------------------------------------------------------------- service master and tariffs

    public List<ServiceItem> services() {
        return jdbc.query("SELECT * FROM services WHERE active ORDER BY category, name", SERVICE);
    }

    public Optional<ServiceItem> service(String code) {
        return jdbc.query("SELECT * FROM services WHERE code = ?", SERVICE, code).stream().findFirst();
    }

    /** The rate for this plan and room; a room-specific row wins over the 'ANY' row. */
    public Optional<BigDecimal> rate(String serviceCode, String ratePlan, String roomCategory) {
        return jdbc.query("SELECT rate FROM tariffs WHERE service_code = ? AND rate_plan = ? AND room_category IN (?, 'ANY') "
                        + "ORDER BY CASE WHEN room_category = 'ANY' THEN 1 ELSE 0 END LIMIT 1",
                (rs, i) -> rs.getBigDecimal(1), serviceCode, ratePlan, roomCategory == null ? "ANY" : roomCategory)
                .stream().findFirst();
    }

    public List<Model.Tariff> tariffs() {
        return jdbc.query("SELECT * FROM tariffs ORDER BY service_code, rate_plan, room_category", (rs, i) ->
                new Model.Tariff(rs.getString("service_code"), rs.getString("rate_plan"), rs.getString("room_category"),
                        rs.getBigDecimal("rate")));
    }

    // ---------------------------------------------------------------- encounters

    public void insert(Encounter e) {
        jdbc.update("INSERT INTO encounters (id, encounter_no, patient_id, type, department, doctor, room_category, bed, "
                        + "rate_plan, status, opened_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                e.id(), e.encounterNo(), e.patientId(), e.type(), e.department(), e.doctor(), e.roomCategory(), e.bed(),
                e.ratePlan(), e.status(), ts(e.openedAt()), ts(e.updatedAt()));
    }

    public Optional<Encounter> encounter(UUID id) {
        return jdbc.query("SELECT * FROM encounters WHERE id = ?", ENCOUNTER, id).stream().findFirst();
    }

    public Optional<Encounter> encounterByNo(String no) {
        return jdbc.query("SELECT * FROM encounters WHERE encounter_no = ?", ENCOUNTER, no).stream().findFirst();
    }

    /** Row lock: charge posting, billing and payments for one encounter happen one at a time. */
    public Optional<Encounter> lockEncounter(UUID id) {
        return jdbc.query("SELECT * FROM encounters WHERE id = ? FOR UPDATE", ENCOUNTER, id).stream().findFirst();
    }

    public List<Encounter> encountersOf(UUID patientId) {
        return jdbc.query("SELECT * FROM encounters WHERE patient_id = ? ORDER BY opened_at DESC", ENCOUNTER, patientId);
    }

    public List<Encounter> encounters(String type, String status, int limit) {
        return jdbc.query("SELECT * FROM encounters WHERE (?::text IS NULL OR type = ?) AND (?::text IS NULL OR status = ?) "
                + "ORDER BY opened_at DESC LIMIT ?", ENCOUNTER, type, type, status, status, limit);
    }

    public void updateStatus(UUID id, String status, Instant dischargedAt, Instant now) {
        jdbc.update("UPDATE encounters SET status = ?, discharged_at = COALESCE(?, discharged_at), updated_at = ? WHERE id = ?",
                status, ts(dischargedAt), ts(now), id);
    }

    // ---------------------------------------------------------------- charges

    /** @return the new charge id, or empty when a bed-day for that date was already posted */
    public Optional<Long> insertCharge(UUID encounterId, String serviceCode, String description, BigDecimal qty,
            BigDecimal rate, BigDecimal amount, LocalDate serviceDate, String source, String postedBy, Instant now) {
        return jdbc.query("INSERT INTO charges (encounter_id, service_code, description, quantity, unit_rate, amount, "
                        + "service_date, source, posted_by, posted_at) VALUES (?,?,?,?,?,?,?,?,?,?) "
                        + "ON CONFLICT (encounter_id, service_code, service_date) WHERE source = 'BED_DAY' AND cancelled_at IS NULL "
                        + "DO NOTHING RETURNING id", (rs, i) -> rs.getLong(1),
                encounterId, serviceCode, description, qty, rate, amount, Date.valueOf(serviceDate), source, postedBy,
                ts(now)).stream().findFirst();
    }

    public List<Charge> charges(UUID encounterId, boolean includeCancelled) {
        return jdbc.query("SELECT c.*, s.category FROM charges c JOIN services s ON s.code = c.service_code "
                + "WHERE c.encounter_id = ? AND (? OR c.cancelled_at IS NULL) ORDER BY c.service_date, c.id",
                CHARGE, encounterId, includeCancelled);
    }

    public Optional<Charge> charge(long id) {
        return jdbc.query("SELECT c.*, s.category FROM charges c JOIN services s ON s.code = c.service_code WHERE c.id = ?",
                CHARGE, id).stream().findFirst();
    }

    public void cancelCharge(long id, String reason, Instant now) {
        jdbc.update("UPDATE charges SET cancelled_at = ?, cancel_reason = ? WHERE id = ?", ts(now), reason, id);
    }

    public BigDecimal chargesTotal(UUID encounterId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM charges WHERE encounter_id = ? AND cancelled_at IS NULL",
                BigDecimal.class, encounterId);
    }

    // ---------------------------------------------------------------- invoices

    public void insert(Invoice inv, List<Charge> lines) {
        jdbc.update("INSERT INTO invoices (id, invoice_no, encounter_id, type, gross, deposits_applied, net_payable, status, "
                        + "created_by, created_at) VALUES (?,?,?,?,?,?,?,?,?,?)", inv.id(), inv.invoiceNo(), inv.encounterId(),
                inv.type(), inv.gross(), inv.depositsApplied(), inv.netPayable(), inv.status(), inv.createdBy(),
                ts(inv.createdAt()));
        int n = 1;
        for (Charge c : lines) {
            jdbc.update("INSERT INTO invoice_lines (invoice_id, line_no, charge_id, service_code, category, description, "
                            + "service_date, quantity, unit_rate, amount) VALUES (?,?,?,?,?,?,?,?,?,?)", inv.id(), n++, c.id(),
                    c.serviceCode(), c.category(), c.description(), Date.valueOf(c.serviceDate()), c.quantity(),
                    c.unitRate(), c.amount());
        }
    }

    public Optional<Invoice> invoice(UUID id) {
        return jdbc.query("SELECT * FROM invoices WHERE id = ?", INVOICE, id).stream().findFirst();
    }

    public Optional<Invoice> invoiceByNo(String no) {
        return jdbc.query("SELECT * FROM invoices WHERE invoice_no = ?", INVOICE, no).stream().findFirst();
    }

    public Optional<Invoice> bindingInvoice(UUID encounterId) {
        return jdbc.query("SELECT * FROM invoices WHERE encounter_id = ? AND type IN ('OP','FINAL')", INVOICE, encounterId)
                .stream().findFirst();
    }

    public List<Invoice> invoices(UUID encounterId) {
        return jdbc.query("SELECT * FROM invoices WHERE encounter_id = ? ORDER BY created_at", INVOICE, encounterId);
    }

    public List<InvoiceLine> lines(UUID invoiceId) {
        return jdbc.query("SELECT * FROM invoice_lines WHERE invoice_id = ? ORDER BY line_no", (rs, i) -> new InvoiceLine(
                rs.getInt("line_no"), rs.getString("service_code"), rs.getString("category"), rs.getString("description"),
                date(rs, "service_date"), rs.getBigDecimal("quantity"), rs.getBigDecimal("unit_rate"),
                rs.getBigDecimal("amount")), invoiceId);
    }

    public void invoiceStatus(UUID id, String status) {
        jdbc.update("UPDATE invoices SET status = ? WHERE id = ?", status, id);
    }

    // ---------------------------------------------------------------- receipts and payment links

    /** @return false if this link or refund already has its receipt (webhook and poll both reporting it) */
    public boolean insert(Receipt r) {
        return jdbc.update("INSERT INTO receipts (id, receipt_no, patient_id, encounter_id, invoice_id, kind, mode, amount, "
                        + "bill_id, refund_id, reference, created_by, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?) "
                        + "ON CONFLICT DO NOTHING", r.id(), r.receiptNo(), r.patientId(), r.encounterId(), r.invoiceId(),
                r.kind(), r.mode(), r.amount(), r.billId(), r.refundId(), r.reference(), r.createdBy(), ts(r.createdAt())) == 1;
    }

    public boolean receiptForBill(UUID billId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM receipts WHERE bill_id = ? AND kind <> 'REFUND')",
                Boolean.class, billId));
    }

    public boolean receiptForRefund(UUID refundId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM receipts WHERE refund_id = ?)",
                Boolean.class, refundId));
    }

    public List<Receipt> receipts(UUID encounterId) {
        return jdbc.query("SELECT * FROM receipts WHERE encounter_id = ? ORDER BY created_at", RECEIPT, encounterId);
    }

    public Optional<Receipt> receiptByNo(String no) {
        return jdbc.query("SELECT * FROM receipts WHERE receipt_no = ?", RECEIPT, no).stream().findFirst();
    }

    public BigDecimal receiptsTotal(UUID encounterId, String kind) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM receipts WHERE encounter_id = ? AND kind = ?",
                BigDecimal.class, encounterId, kind);
    }

    public void link(UUID billId, String purpose, UUID encounterId, UUID invoiceId) {
        jdbc.update("INSERT INTO bill_links (bill_id, purpose, encounter_id, invoice_id) VALUES (?,?,?,?)",
                billId, purpose, encounterId, invoiceId);
    }

    public record Link(UUID billId, String purpose, UUID encounterId, UUID invoiceId) {
    }

    public Optional<Link> linkOf(UUID billId) {
        return jdbc.query("SELECT * FROM bill_links WHERE bill_id = ?", (rs, i) -> new Link(rs.getObject("bill_id", UUID.class),
                rs.getString("purpose"), rs.getObject("encounter_id", UUID.class), rs.getObject("invoice_id", UUID.class)),
                billId).stream().findFirst();
    }

    /** Payment links of an encounter with their HPG state, newest first. */
    public record LinkView(UUID billId, String billNo, String purpose, BigDecimal amount, String status, String checkoutUrl,
            BigDecimal refunded) {
    }

    public List<LinkView> links(UUID encounterId) {
        return jdbc.query("SELECT b.id, b.bill_no, l.purpose, b.amount, b.status, b.checkout_url, b.refunded_amount "
                + "FROM bill_links l JOIN bills b ON b.id = l.bill_id WHERE l.encounter_id = ? ORDER BY b.created_at DESC",
                (rs, i) -> new LinkView(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getBigDecimal(4),
                        rs.getString(5), rs.getString(6), rs.getBigDecimal(7)), encounterId);
    }

    /** Money asked for online that has not arrived yet (links still open). */
    public BigDecimal pendingOnline(UUID encounterId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(b.amount), 0) FROM bill_links l JOIN bills b ON b.id = l.bill_id "
                + "WHERE l.encounter_id = ? AND b.status IN ('QUEUED', 'AWAITING_PAYMENT')", BigDecimal.class, encounterId);
    }

    /** Refunds requested online for this encounter that HPG has not completed or failed yet. */
    public BigDecimal refundsInFlight(UUID encounterId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(r.amount), 0) FROM refunds r JOIN bill_links l ON l.bill_id = r.bill_id "
                + "WHERE l.encounter_id = ? AND r.status IN ('REQUESTED', 'PROCESSING')", BigDecimal.class, encounterId);
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    private static LocalDate date(ResultSet rs, String col) throws SQLException {
        Date d = rs.getDate(col);
        return d == null ? null : d.toLocalDate();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }
}
