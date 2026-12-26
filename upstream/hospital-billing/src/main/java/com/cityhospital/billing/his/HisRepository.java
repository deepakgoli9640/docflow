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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class HisRepository {

    private static final RowMapper<Patient> PATIENT = (rs, i) -> new Patient(rs.getObject("id", UUID.class),
            rs.getString("uhid"), rs.getString("name"), rs.getString("gender"), date(rs, "date_of_birth"),
            rs.getString("phone"), rs.getString("email"), rs.getString("address"), instant(rs, "created_at"));
    private static final RowMapper<ServiceItem> SERVICE = (rs, i) -> new ServiceItem(rs.getString("code"),
            rs.getString("name"), rs.getString("department"), rs.getString("category"), rs.getString("unit"),
            rs.getBoolean("variable_price"), rs.getBoolean("active"), rs.getBigDecimal("gst_rate"));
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
            rs.getString("status"), rs.getString("created_by"), instant(rs, "created_at"), rs.getString("payer_code"),
            rs.getBigDecimal("non_payable"), rs.getBigDecimal("proportionate_cut"), rs.getBigDecimal("copay_amount"),
            rs.getBigDecimal("over_limit"), rs.getBigDecimal("payer_amount"), rs.getBigDecimal("patient_amount"));
    private static final RowMapper<Model.Payer> PAYER = (rs, i) -> new Model.Payer(rs.getString("code"),
            rs.getString("name"), rs.getString("type"), rs.getString("tpa"), rs.getString("rate_plan"),
            rs.getInt("credit_days"), rs.getBoolean("active"));
    private static final RowMapper<Model.Coverage> COVERAGE = (rs, i) -> new Model.Coverage(
            rs.getObject("encounter_id", UUID.class), rs.getString("payer_code"), rs.getString("policy_no"),
            rs.getString("member_id"), rs.getBigDecimal("sum_insured"), rs.getBigDecimal("copay_pct"),
            rs.getBigDecimal("room_rent_limit"), rs.getString("created_by"), instant(rs, "created_at"));
    private static final RowMapper<Model.Preauth> PREAUTH = (rs, i) -> new Model.Preauth(rs.getObject("id", UUID.class),
            rs.getString("preauth_no"), rs.getObject("encounter_id", UUID.class), rs.getString("kind"),
            rs.getBigDecimal("requested_amount"), rs.getString("diagnosis"), rs.getString("status"),
            rs.getBigDecimal("approved_amount"), rs.getString("tpa_reference"), rs.getString("remarks"),
            rs.getString("requested_by"), instant(rs, "requested_at"), rs.getString("decided_by"),
            instant(rs, "decided_at"));
    private static final RowMapper<Model.Claim> CLAIM = (rs, i) -> new Model.Claim(rs.getObject("id", UUID.class),
            rs.getString("claim_no"), rs.getObject("encounter_id", UUID.class), rs.getObject("invoice_id", UUID.class),
            rs.getString("payer_code"), rs.getBigDecimal("claim_amount"), rs.getString("status"),
            rs.getBigDecimal("settled_amount"), rs.getBigDecimal("tds_amount"), rs.getBigDecimal("disallowed_amount"),
            rs.getString("disallowance_action"), rs.getString("utr"), rs.getString("remarks"),
            instant(rs, "submitted_at"), instant(rs, "due_at"), rs.getString("settled_by"), instant(rs, "settled_at"));
    private static final RowMapper<Receipt> RECEIPT = (rs, i) -> new Receipt(rs.getObject("id", UUID.class),
            rs.getString("receipt_no"), rs.getObject("patient_id", UUID.class), rs.getObject("encounter_id", UUID.class),
            rs.getObject("invoice_id", UUID.class), rs.getString("kind"), rs.getString("mode"), rs.getBigDecimal("amount"),
            rs.getObject("bill_id", UUID.class), rs.getObject("refund_id", UUID.class), rs.getString("reference"),
            rs.getString("created_by"), instant(rs, "created_at"), rs.getObject("shift_id", UUID.class));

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

    public void insert(Invoice inv, List<Model.BillLine> lines, List<ClaimSplitter.LineResult> split) {
        jdbc.update("INSERT INTO invoices (id, invoice_no, encounter_id, type, gross, deposits_applied, net_payable, status, "
                        + "created_by, created_at, payer_code, non_payable, proportionate_cut, copay_amount, over_limit, "
                        + "payer_amount, patient_amount) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", inv.id(), inv.invoiceNo(),
                inv.encounterId(), inv.type(), inv.gross(), inv.depositsApplied(), inv.netPayable(), inv.status(),
                inv.createdBy(), ts(inv.createdAt()), inv.payerCode(), inv.nonPayable(), inv.proportionateCut(),
                inv.copayAmount(), inv.overLimit(), inv.payerAmount(), inv.patientAmount());
        for (int n = 0; n < lines.size(); n++) {
            Model.BillLine c = lines.get(n);
            ClaimSplitter.LineResult r = split == null ? null : split.get(n);
            String remark = r != null && r.remark() != null ? r.remark() : c.remark();
            jdbc.update("INSERT INTO invoice_lines (invoice_id, line_no, charge_id, service_code, category, description, "
                            + "service_date, quantity, unit_rate, amount, admissible, remark) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    inv.id(), n + 1, c.chargeId(), c.serviceCode(), c.category(), c.description(),
                    Date.valueOf(c.serviceDate() == null ? inv.createdAt().atZone(java.time.ZoneOffset.UTC).toLocalDate()
                            : c.serviceDate()),
                    c.quantity(), c.unitRate(), c.amount(), r == null ? null : r.admissible(), remark);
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
                rs.getBigDecimal("amount"), rs.getBigDecimal("admissible"), rs.getString("remark")), invoiceId);
    }

    public void invoiceStatus(UUID id, String status) {
        jdbc.update("UPDATE invoices SET status = ? WHERE id = ?", status, id);
    }

    // ---------------------------------------------------------------- receipts and payment links

    /** @return false if this link or refund already has its receipt (webhook and poll both reporting it) */
    public boolean insert(Receipt r) {
        return jdbc.update("INSERT INTO receipts (id, receipt_no, patient_id, encounter_id, invoice_id, kind, mode, amount, "
                        + "bill_id, refund_id, reference, created_by, created_at, shift_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) "
                        + "ON CONFLICT DO NOTHING", r.id(), r.receiptNo(), r.patientId(), r.encounterId(), r.invoiceId(),
                r.kind(), r.mode(), r.amount(), r.billId(), r.refundId(), r.reference(), r.createdBy(), ts(r.createdAt()),
                r.shiftId()) == 1;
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

    // ---------------------------------------------------------------- payers, coverage, pre-auth, claims

    public List<Model.Payer> payers() {
        return jdbc.query("SELECT * FROM payers WHERE active ORDER BY type DESC, name", PAYER);
    }

    public Optional<Model.Payer> payer(String code) {
        return jdbc.query("SELECT * FROM payers WHERE code = ?", PAYER, code).stream().findFirst();
    }

    public Optional<Model.Coverage> coverage(UUID encounterId) {
        return jdbc.query("SELECT * FROM coverages WHERE encounter_id = ?", COVERAGE, encounterId).stream().findFirst();
    }

    public void insert(Model.Coverage c) {
        jdbc.update("INSERT INTO coverages (encounter_id, payer_code, policy_no, member_id, sum_insured, copay_pct, "
                        + "room_rent_limit, created_by, created_at) VALUES (?,?,?,?,?,?,?,?,?)", c.encounterId(), c.payerCode(),
                c.policyNo(), c.memberId(), c.sumInsured(), c.copayPct(), c.roomRentLimit(), c.createdBy(),
                ts(c.createdAt()));
    }

    public void ratePlan(UUID encounterId, String ratePlan, Instant now) {
        jdbc.update("UPDATE encounters SET rate_plan = ?, updated_at = ? WHERE id = ?", ratePlan, ts(now), encounterId);
    }

    public void reprice(long chargeId, BigDecimal rate, BigDecimal amount) {
        jdbc.update("UPDATE charges SET unit_rate = ?, amount = ? WHERE id = ?", rate, amount, chargeId);
    }

    public void insert(Model.Preauth p) {
        jdbc.update("INSERT INTO preauths (id, preauth_no, encounter_id, kind, requested_amount, diagnosis, status, "
                        + "requested_by, requested_at) VALUES (?,?,?,?,?,?,?,?,?)", p.id(), p.preauthNo(), p.encounterId(),
                p.kind(), p.requestedAmount(), p.diagnosis(), p.status(), p.requestedBy(), ts(p.requestedAt()));
    }

    public List<Model.Preauth> preauths(UUID encounterId) {
        return jdbc.query("SELECT * FROM preauths WHERE encounter_id = ? ORDER BY requested_at", PREAUTH, encounterId);
    }

    public Optional<Model.Preauth> preauthByNo(String no) {
        return jdbc.query("SELECT * FROM preauths WHERE preauth_no = ?", PREAUTH, no).stream().findFirst();
    }

    public void decide(UUID id, String status, BigDecimal approved, String tpaReference, String remarks, String by,
            Instant now) {
        jdbc.update("UPDATE preauths SET status = ?, approved_amount = ?, tpa_reference = ?, remarks = ?, decided_by = ?, "
                + "decided_at = ? WHERE id = ?", status, approved, tpaReference, remarks, by, ts(now), id);
    }

    public BigDecimal approvedTotal(UUID encounterId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(approved_amount), 0) FROM preauths WHERE encounter_id = ? "
                + "AND status = 'APPROVED'", BigDecimal.class, encounterId);
    }

    public void insert(Model.Claim c) {
        jdbc.update("INSERT INTO claims (id, claim_no, encounter_id, invoice_id, payer_code, claim_amount, status, "
                        + "submitted_at, due_at) VALUES (?,?,?,?,?,?,?,?,?)", c.id(), c.claimNo(), c.encounterId(),
                c.invoiceId(), c.payerCode(), c.claimAmount(), c.status(), ts(c.submittedAt()), ts(c.dueAt()));
    }

    public Optional<Model.Claim> claimOf(UUID encounterId) {
        return jdbc.query("SELECT * FROM claims WHERE encounter_id = ?", CLAIM, encounterId).stream().findFirst();
    }

    public Optional<Model.Claim> claimByNo(String no) {
        return jdbc.query("SELECT * FROM claims WHERE claim_no = ?", CLAIM, no).stream().findFirst();
    }

    public Optional<Model.Claim> lockClaim(UUID id) {
        return jdbc.query("SELECT * FROM claims WHERE id = ? FOR UPDATE", CLAIM, id).stream().findFirst();
    }

    public List<Model.Claim> claims(String status, int limit) {
        return jdbc.query("SELECT * FROM claims WHERE (?::text IS NULL OR status = ?) ORDER BY submitted_at DESC LIMIT ?",
                CLAIM, status, status, limit);
    }

    public void settleClaim(UUID id, String status, BigDecimal settled, BigDecimal tds, BigDecimal disallowed,
            String action, String utr, String remarks, String by, Instant now) {
        jdbc.update("UPDATE claims SET status = ?, settled_amount = ?, tds_amount = ?, disallowed_amount = ?, "
                        + "disallowance_action = ?, utr = ?, remarks = ?, settled_by = ?, settled_at = ? WHERE id = ?",
                status, settled, tds, disallowed, action, utr, remarks, by, ts(now), id);
    }

    /** Outstanding receivable per payer, bucketed by how late it is (the ageing report finance reviews). */
    public record Ageing(String payerCode, String payerName, int open, BigDecimal outstanding, BigDecimal notDue,
            BigDecimal overdue30, BigDecimal overdue60, BigDecimal overdueMore) {
    }

    public List<Ageing> ageing(Instant now) {
        Timestamp t = ts(now);
        return jdbc.query("SELECT p.code, p.name, COUNT(*), SUM(c.claim_amount), "
                        + "COALESCE(SUM(c.claim_amount) FILTER (WHERE c.due_at >= ?), 0), "
                        + "COALESCE(SUM(c.claim_amount) FILTER (WHERE c.due_at < ? AND c.due_at >= ?::timestamptz - interval '30 days'), 0), "
                        + "COALESCE(SUM(c.claim_amount) FILTER (WHERE c.due_at < ?::timestamptz - interval '30 days' "
                        + "  AND c.due_at >= ?::timestamptz - interval '60 days'), 0), "
                        + "COALESCE(SUM(c.claim_amount) FILTER (WHERE c.due_at < ?::timestamptz - interval '60 days'), 0) "
                        + "FROM claims c JOIN payers p ON p.code = c.payer_code WHERE c.status = 'SUBMITTED' "
                        + "GROUP BY p.code, p.name ORDER BY 4 DESC",
                (rs, i) -> new Ageing(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getBigDecimal(4),
                        rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getBigDecimal(7), rs.getBigDecimal(8)),
                t, t, t, t, t, t);
    }

    // ---------------------------------------------------------------- packages, discounts, GST

    private static final RowMapper<Model.PackageDef> PACKAGE = (rs, i) -> new Model.PackageDef(rs.getString("code"),
            rs.getString("name"), rs.getString("department"),
            java.util.Set.of(rs.getString("includes").split(",")), rs.getInt("stay_days"),
            rs.getBigDecimal("pharmacy_cap"), rs.getBoolean("active"));
    private static final RowMapper<Model.Discount> DISCOUNT = (rs, i) -> new Model.Discount(rs.getObject("id", UUID.class),
            rs.getObject("encounter_id", UUID.class), rs.getString("scope"), rs.getString("kind"),
            rs.getBigDecimal("value"), rs.getString("reason_type"), rs.getString("reason"), rs.getString("status"),
            rs.getString("requested_by"), instant(rs, "requested_at"), rs.getString("decided_by"),
            instant(rs, "decided_at"), rs.getString("remarks"));

    public List<Model.PackageDef> packages() {
        return jdbc.query("SELECT * FROM packages WHERE active ORDER BY name", PACKAGE);
    }

    public Optional<Model.PackageDef> packageDef(String code) {
        return jdbc.query("SELECT * FROM packages WHERE code = ?", PACKAGE, code).stream().findFirst();
    }

    public Optional<BigDecimal> packagePrice(String code, String roomCategory) {
        return jdbc.query("SELECT price FROM package_rates WHERE package_code = ? AND room_category = ?",
                (rs, i) -> rs.getBigDecimal(1), code, roomCategory).stream().findFirst();
    }

    public Map<String, Map<String, BigDecimal>> packageRates() {
        Map<String, Map<String, BigDecimal>> out = new java.util.LinkedHashMap<>();
        jdbc.query("SELECT * FROM package_rates ORDER BY package_code, price", (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                out.computeIfAbsent(rs.getString("package_code"), k -> new java.util.LinkedHashMap<>())
                        .put(rs.getString("room_category"), rs.getBigDecimal("price")));
        return out;
    }

    public Optional<Model.EncounterPackage> encounterPackage(UUID encounterId) {
        return jdbc.query("SELECT * FROM encounter_packages WHERE encounter_id = ?", (rs, i) -> new Model.EncounterPackage(
                rs.getObject("encounter_id", UUID.class), rs.getString("package_code"), rs.getBigDecimal("price"),
                rs.getString("applied_by"), instant(rs, "applied_at")), encounterId).stream().findFirst();
    }

    public void insert(Model.EncounterPackage p) {
        jdbc.update("INSERT INTO encounter_packages (encounter_id, package_code, price, applied_by, applied_at) "
                + "VALUES (?,?,?,?,?)", p.encounterId(), p.packageCode(), p.price(), p.appliedBy(), ts(p.appliedAt()));
    }

    public void insert(Model.Discount d) {
        jdbc.update("INSERT INTO discounts (id, encounter_id, scope, kind, value, reason_type, reason, status, "
                        + "requested_by, requested_at) VALUES (?,?,?,?,?,?,?,?,?,?)", d.id(), d.encounterId(), d.scope(),
                d.kind(), d.value(), d.reasonType(), d.reason(), d.status(), d.requestedBy(), ts(d.requestedAt()));
    }

    public List<Model.Discount> discounts(UUID encounterId) {
        return jdbc.query("SELECT * FROM discounts WHERE encounter_id = ? ORDER BY requested_at", DISCOUNT, encounterId);
    }

    public List<Model.Discount> pendingDiscounts() {
        return jdbc.query("SELECT * FROM discounts WHERE status = 'REQUESTED' ORDER BY requested_at", DISCOUNT);
    }

    public Optional<Model.Discount> lockDiscount(UUID id) {
        return jdbc.query("SELECT * FROM discounts WHERE id = ? FOR UPDATE", DISCOUNT, id).stream().findFirst();
    }

    public void decideDiscount(UUID id, String status, String by, String remarks, Instant now) {
        jdbc.update("UPDATE discounts SET status = ?, decided_by = ?, remarks = ?, decided_at = ? WHERE id = ?",
                status, by, remarks, ts(now), id);
    }

    public Map<String, BigDecimal> gstRates() {
        Map<String, BigDecimal> out = new HashMap<>();
        jdbc.query("SELECT code, gst_rate FROM services WHERE gst_rate > 0",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> out.put(rs.getString(1), rs.getBigDecimal(2)));
        return out;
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
