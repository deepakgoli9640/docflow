package com.cityhospital.billing.his;

import com.cityhospital.billing.bill.Bill;
import com.cityhospital.billing.bill.BillRepository;
import com.cityhospital.billing.bill.BillStatus;
import com.cityhospital.billing.bill.Refund;
import com.cityhospital.billing.hpg.ConnectionService;
import com.cityhospital.billing.his.Model.Account;
import com.cityhospital.billing.his.Model.Charge;
import com.cityhospital.billing.his.Model.Encounter;
import com.cityhospital.billing.his.Model.Invoice;
import com.cityhospital.billing.his.Model.Patient;
import com.cityhospital.billing.his.Model.Receipt;
import com.cityhospital.billing.outbox.Dispatcher;
import com.cityhospital.billing.webhook.SignatureVerifier;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The hospital billing module end to end: registration, OP and IP billing, deposits, bed-days, discharge,
 * counter and online money through a fake HPG (WireMock), on a real Postgres. The clock is moved by hand.
 */
@SpringBootTest(properties = {
        "billing.scheduling-enabled=false",
        "billing.read-timeout=1s",
        "billing.dispatch.base-backoff=1ms",
        "billing.dispatch.max-backoff=5ms",
        "billing.data-dir=target/test-data",
        "billing.public-url=http://billing.test"})
@AutoConfigureMockMvc
class HisFlowIT {

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    static final WireMockServer HPG = new WireMockServer(wireMockConfig().dynamicPort());
    static final String WEBHOOK_SECRET = "whsec_his";
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    static {
        POSTGRES.start();
        HPG.start();
    }

    @AfterAll
    static void stop() {
        HPG.stop();
    }

    /** A clock the test moves forward (days in hospital). */
    static final class MovableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-03-02T04:30:00Z"); // 10:00 IST

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    @TestConfiguration
    static class Clocks {
        @Bean
        @Primary
        MovableClock movableClock() {
            return new MovableClock();
        }
    }

    @Autowired HisService his;
    @Autowired HisRepository repo;
    @Autowired BillRepository bills;
    @Autowired Dispatcher dispatcher;
    @Autowired ConnectionService connections;
    @Autowired MovableClock clock;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired CashierService cashier;
    @Autowired ShiftRepository shifts;

    @BeforeEach
    void connect() {
        HPG.resetAll();
        HPG.stubFor(post(urlEqualTo("/oauth2/token")).willReturn(json(200,
                "{\"access_token\":\"tok\",\"token_type\":\"Bearer\",\"expires_in\":900}")));
        HPG.stubFor(get(urlEqualTo("/api/v1/merchants/me")).willReturn(json(200,
                "{\"id\":\"" + UUID.randomUUID() + "\",\"legalName\":\"City Hospital Pvt Ltd\",\"status\":\"ACTIVE\"}")));
        connections.save(HPG.baseUrl(), "hpgk_test", "secret", WEBHOOK_SECRET);
        jdbc.update("UPDATE hpg_requests SET status = 'SUCCEEDED' WHERE status = 'PENDING'");
        if (shifts.openShift("desk").isEmpty()) {
            cashier.open("desk", "Main billing counter", BigDecimal.ZERO);   // counter money needs an open shift
        }
    }

    // ------------------------------------------------------------------ registration

    @Test
    void aPatientIsRegisteredOnceWithOneUhid() {
        Patient p = his.register(patient("Kavya Reddy", "+919811110001"));
        assertThat(p.uhid()).matches("CH\\d{6}");
        assertThatThrownBy(() -> his.register(patient("kavya  reddy", "+919811110001")))
                .hasMessageContaining("already registered as UHID " + p.uhid());
        // Same phone, different person (a family member): allowed.
        assertThat(his.register(patient("Ravi Reddy", "+919811110001")).uhid()).isNotEqualTo(p.uhid());
    }

    // ------------------------------------------------------------------ outpatient

    @Test
    void outpatientVisitIsBilledAndSettledPartlyAtTheCounterAndPartlyOnline() throws Exception {
        Patient p = his.register(patient("Suresh Kumar", "+919811110002"));
        Encounter op = his.openOpVisit(p.uhid(), "CONS-CARD", "Dr. Meera Iyer", "desk");
        assertThat(codes(op)).containsExactly("REG-FEE", "CONS-CARD");

        his.postCharge(op.encounterNo(), "CARD-ECG", BigDecimal.ONE, null, null, null, "desk");
        Charge wrong = his.postCharge(op.encounterNo(), "CARD-ECHO", BigDecimal.ONE, null, null, null, "desk");
        his.cancelCharge(op.encounterNo(), wrong.id(), "Ordered by mistake", "desk");
        his.postCharge(op.encounterNo(), "LAB-LIPID", BigDecimal.ONE, null, null, null, "desk");

        Invoice bill = his.opBill(op.encounterNo(), "desk");
        // 200 registration + 1200 cardiology + 300 ECG + 650 lipid; the cancelled echo is not billed
        assertThat(bill.gross()).isEqualByComparingTo("2350.00");
        assertThat(bill.netPayable()).isEqualByComparingTo("2350.00");
        assertThat(bill.invoiceNo()).startsWith("OPB-2026-");
        assertThat(repo.lines(bill.id())).hasSize(4);
        assertThatThrownBy(() -> his.postCharge(op.encounterNo(), "LAB-CBC", BigDecimal.ONE, null, null, null, "desk"))
                .hasMessageContaining("charges are closed");

        Receipt cash = his.collectAtCounter(op.encounterNo(), "PAYMENT", "CASH", new BigDecimal("350.00"), null, "desk");
        assertThat(cash.receiptNo()).startsWith("RCT-2026-");

        Bill link = linkAwaitingPayment(() -> his.requestOnline(op.encounterNo(), "BILL_PAYMENT",
                new BigDecimal("2000.00"), "desk"));
        assertThatThrownBy(() -> his.collectAtCounter(op.encounterNo(), "PAYMENT", "CASH", new BigDecimal("10.00"),
                null, "desk")).hasMessageContaining("payment link for the rest is still open");

        capture(link, 3);

        List<Receipt> receipts = repo.receipts(op.id());
        assertThat(receipts).extracting(Receipt::mode).containsExactly("CASH", "ONLINE");
        assertThat(receipts.get(1).reference()).isEqualTo(link.hpgPaymentId().toString());
        assertThat(repo.invoice(bill.id()).orElseThrow().status()).isEqualTo("SETTLED");
        assertThat(repo.encounter(op.id()).orElseThrow().status()).isEqualTo("SETTLED");

        // A second visit carries no registration fee.
        Encounter again = his.openOpVisit(p.uhid(), "CONS-GM", "Dr. Meera Iyer", "desk");
        assertThat(codes(again)).containsExactly("CONS-GM");
    }

    @Test
    void theSamePaymentReportedTwiceGivesOneReceipt() throws Exception {
        Patient p = his.register(patient("Lakshmi Devi", "+919811110003"));
        Encounter op = his.openOpVisit(p.uhid(), "CONS-GM", "Dr. Meera Iyer", "desk");
        his.opBill(op.encounterNo(), "desk");
        Bill link = linkAwaitingPayment(() -> his.requestOnline(op.encounterNo(), "BILL_PAYMENT",
                new BigDecimal("1000.00"), "desk"));

        capture(link, 3);
        String again = event("payment.captured", 3, link, "CAPTURED");
        deliver(again).andExpect(status().isOk());                       // a re-delivery, new event id, same sequence

        assertThat(repo.receipts(op.id())).hasSize(1);
        assertThat(his.account(op.id()).balance()).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------ inpatient

    @Test
    void inpatientStayWithAdvanceBedDaysAndRefundOfTheExcessThroughHpg() throws Exception {
        Patient p = his.register(patient("Asha Rao", "+919811110004"));
        Encounter ip = his.admit(p.uhid(), "General Medicine", "Dr. Arjun Rao", "SEMI_PRIVATE", "W3-12", "desk");
        assertThat(ip.encounterNo()).startsWith("IP-2026-");
        assertThat(codes(ip)).containsExactly("REG-FEE", "MRD-FEE", "ROOM-RENT", "NURSING");
        assertThatThrownBy(() -> his.admit(p.uhid(), "Cardiology", "Dr. X", "ICU", "ICU-1", "desk"))
                .hasMessageContaining("already admitted");

        Bill advance = linkAwaitingPayment(() -> his.requestOnline(ip.encounterNo(), "ADVANCE",
                new BigDecimal("30000.00"), "desk"));
        capture(advance, 3);
        assertThat(repo.receipts(ip.id())).singleElement().satisfies(r -> {
            assertThat(r.kind()).isEqualTo("ADVANCE");
            assertThat(r.mode()).isEqualTo("ONLINE");
        });

        // Two nights later: day 1 was charged at admission, the job adds day 2 (once, however often it runs).
        // Today is charged only after midnight passes.
        clock.advance(Duration.ofDays(2));
        his.postAllBedDays();
        his.postAllBedDays();
        assertThat(codes(ip).stream().filter(c -> c.equals("ROOM-RENT"))).hasSize(2);

        his.postCharge(ip.encounterNo(), "VISIT-IP", new BigDecimal("2"), null, null, null, "nurse");
        his.postCharge(ip.encounterNo(), "PHARMACY", BigDecimal.ONE, new BigDecimal("2845.50"), "IV antibiotics", null,
                "pharmacy");
        Invoice interim = his.interimBill(ip.encounterNo(), "desk");
        assertThat(interim.status()).isEqualTo("STATEMENT");

        clock.advance(Duration.ofHours(5));                               // discharge the same day: not charged
        Invoice fin = his.discharge(ip.encounterNo(), "desk");
        // 200 + 300 + 2 days x (3500 + 800) + 2 visits x 800 + 2845.50
        assertThat(fin.gross()).isEqualByComparingTo("13545.50");
        assertThat(fin.depositsApplied()).isEqualByComparingTo("30000.00");
        assertThat(fin.netPayable()).isEqualByComparingTo("-16454.50");
        assertThat(fin.status()).isEqualTo("REFUND_DUE");
        assertThat(repo.encounter(ip.id()).orElseThrow().status()).isEqualTo("DISCHARGED");

        UUID hpgRefund = UUID.randomUUID();
        HPG.stubFor(post(urlEqualTo("/api/v1/refunds")).willReturn(json(201,
                "{\"id\":\"" + hpgRefund + "\",\"status\":\"PROCESSING\"}")));
        List<Refund> refunds = his.refundExcessOnline(ip.encounterNo(), "Excess advance", "desk");
        assertThat(refunds).singleElement().satisfies(r -> assertThat(r.amount()).isEqualByComparingTo("16454.50"));
        assertThatThrownBy(() -> his.refundExcessOnline(ip.encounterNo(), "again", "desk"))
                .hasMessageContaining("Nothing is owed");                // the one in flight counts
        dispatcher.sweep();
        assertThat(HPG.findAll(postRequestedFor(urlEqualTo("/api/v1/refunds"))).getFirst().getBodyAsString())
                .contains("\"paymentId\":\"" + advance.hpgPaymentId() + "\"").contains("\"amount\":\"16454.50\"");

        String done = "{\"eventId\":\"evt-" + UUID.randomUUID() + "\",\"type\":\"refund.completed\",\"sequence\":5,"
                + "\"data\":{\"refundId\":\"" + hpgRefund + "\",\"paymentId\":\"" + advance.hpgPaymentId()
                + "\",\"status\":\"COMPLETED\",\"amount\":{\"amount\":\"16454.50\",\"currency\":\"INR\"}}}";
        deliver(done).andExpect(content().string("APPLIED"));

        Receipt voucher = repo.receipts(ip.id()).getLast();
        assertThat(voucher.kind()).isEqualTo("REFUND");
        assertThat(voucher.receiptNo()).startsWith("RFV-2026-");
        assertThat(voucher.reference()).isEqualTo(hpgRefund.toString());
        assertThat(repo.invoice(fin.id()).orElseThrow().status()).isEqualTo("SETTLED");
        assertThat(repo.encounter(ip.id()).orElseThrow().status()).isEqualTo("SETTLED");
    }

    @Test
    void inpatientWhoseAdvanceFallsShortPaysTheRestAndCanBeRefundedAtTheCounter() throws Exception {
        Patient p = his.register(patient("Imran Khan", "+919811110005"));
        Encounter ip = his.admit(p.uhid(), "Orthopaedics", "Dr. Arjun Rao", "PRIVATE", "P-204", "desk");
        his.collectAtCounter(ip.encounterNo(), "ADVANCE", "CARD", new BigDecimal("5000.00"), "AUTH81234", "desk");
        assertThatThrownBy(() -> his.collectAtCounter(ip.encounterNo(), "ADVANCE", "UPI", new BigDecimal("10.00"), "",
                "desk")).hasMessageContaining("UPI reference");
        his.postCharge(ip.encounterNo(), "OT-MINOR", BigDecimal.ONE, null, null, null, "ot");

        Invoice fin = his.discharge(ip.encounterNo(), "desk");
        // 200 + 300 + 1 x (5500 + 1000) + 15000 + 5% GST on the 5,500 room (275) - 5000 advance
        assertThat(fin.netPayable()).isEqualByComparingTo("17275.00");
        assertThat(fin.status()).isEqualTo("UNPAID");
        assertThatThrownBy(() -> his.requestOnline(ip.encounterNo(), "BILL_PAYMENT", new BigDecimal("17275.01"), "desk"))
                .hasMessageContaining("At most 17275.00");

        // The family pays 17,500 in cash by mistake... the counter only takes what is owed.
        assertThatThrownBy(() -> his.collectAtCounter(ip.encounterNo(), "PAYMENT", "CASH", new BigDecimal("17500.00"),
                null, "desk")).hasMessageContaining("At most 17275.00");
        his.collectAtCounter(ip.encounterNo(), "PAYMENT", "CASH", new BigDecimal("17275.00"), null, "desk");
        assertThat(repo.invoice(fin.id()).orElseThrow().status()).isEqualTo("SETTLED");

        // A late-cancelled charge cannot happen after discharge, so nothing is due back...
        assertThatThrownBy(() -> his.refundAtCounter(ip.encounterNo(), "CASH", new BigDecimal("1.00"), null, "desk"))
                .hasMessageContaining("Nothing is owed");
    }

    @Test
    void bedDaysAreChargedAtTheRoomCategoryRate() {
        Patient p = his.register(patient("Neha Gupta", "+919811110006"));
        Encounter icu = his.admit(p.uhid(), "Cardiology", "Dr. Arjun Rao", "ICU", "ICU-3", "desk");
        Account a = his.account(icu.id());
        // registration 200 + admission file 300 + ICU room 12000 + ICU nursing 3000
        assertThat(a.charges()).isEqualByComparingTo("15500.00");
    }

    // ------------------------------------------------------------------ insurance and corporate

    @Test
    void insuredInpatientIsSplitBetweenInsurerAndPatientAndTheClaimIsSettled() {
        Patient p = his.register(patient("Farah Sheikh", "+919811110010"));
        Encounter ip = his.admit(p.uhid(), "General Surgery", "Dr. Arjun Rao", "PRIVATE", "P-301", "desk");
        // 200 + 300 + 5,500 + 1,000 at cash rates, + 5% GST on a room above 5,000/day (137.50 CGST + 137.50 SGST)
        assertThat(his.account(ip.id()).charges()).isEqualByComparingTo("7275.00");

        his.attachCoverage(ip.encounterNo(), "SUNSHIELD", "SS-POL-7781", "MEM-001", new BigDecimal("300000"),
                BigDecimal.TEN, new BigDecimal("3500"), "insurance-desk");
        // Re-priced to the insurer's agreed tariff: private room 5,000 (not 5,500); others fall back to cash rates.
        assertThat(his.account(ip.id()).charges()).isEqualByComparingTo("6500.00");
        assertThat(repo.encounter(ip.id()).orElseThrow().ratePlan()).isEqualTo("INSURANCE");

        var pa = his.requestPreauth(ip.encounterNo(), new BigDecimal("50000"), "Acute appendicitis - laparoscopic", "desk");
        assertThat(pa.kind()).isEqualTo("INITIAL");
        assertThatThrownBy(() -> his.requestPreauth(ip.encounterNo(), new BigDecimal("1000"), "x", "desk"))
                .hasMessageContaining("already with the TPA");
        assertThatThrownBy(() -> his.decidePreauth(pa.preauthNo(), "APPROVED", new BigDecimal("60000"), "R1", null, "desk"))
                .hasMessageContaining("cannot approve more");
        his.decidePreauth(pa.preauthNo(), "APPROVED", new BigDecimal("40000"), "MLK-APR-5531", null, "insurance-desk");
        assertThat(his.account(ip.id()).payerShareEstimated()).isTrue();

        his.collectAtCounter(ip.encounterNo(), "ADVANCE", "CASH", new BigDecimal("5000.00"), null, "desk");
        his.postCharge(ip.encounterNo(), "OT-MINOR", BigDecimal.ONE, null, null, null, "ot");
        his.postCharge(ip.encounterNo(), "PHARMACY", BigDecimal.ONE, new BigDecimal("4000"), null, null, "pharmacy");
        his.postCharge(ip.encounterNo(), "LAB-CBC", BigDecimal.ONE, null, null, null, "lab");
        his.postCharge(ip.encounterNo(), "CONSUMABLES", BigDecimal.ONE, new BigDecimal("1200"), "OT kit", null, "ot");
        his.postCharge(ip.encounterNo(), "VISIT-IP", new BigDecimal("2"), null, null, null, "nurse");

        Invoice fin = his.discharge(ip.encounterNo(), "desk");
        assertThat(fin.gross()).isEqualByComparingTo("27550.00");
        assertThat(fin.payerCode()).isEqualTo("SUNSHIELD");
        assertThat(fin.nonPayable()).isEqualByComparingTo("1700.00");
        assertThat(fin.proportionateCut()).isEqualByComparingTo("6450.00");
        assertThat(fin.copayAmount()).isEqualByComparingTo("1940.00");
        assertThat(fin.payerAmount()).isEqualByComparingTo("17460.00");
        assertThat(fin.patientAmount()).isEqualByComparingTo("10090.00");
        assertThat(fin.netPayable()).isEqualByComparingTo("5090.00");
        assertThat(repo.lines(fin.id())).anySatisfy(l -> assertThat(l.remark()).startsWith("Proportionate deduction"));

        var claim = repo.claimOf(ip.id()).orElseThrow();
        assertThat(claim.claimNo()).startsWith("CLM-2026-");
        assertThat(claim.claimAmount()).isEqualByComparingTo("17460.00");
        assertThat(claim.dueAt()).isEqualTo(claim.submittedAt().plus(Duration.ofDays(30)));

        his.collectAtCounter(ip.encounterNo(), "PAYMENT", "CASH", new BigDecimal("5090.00"), null, "desk");
        assertThat(repo.encounter(ip.id()).orElseThrow().status()).isEqualTo("SETTLED");

        // Six weeks later the insurer pays 15,000, deducts 1,746 TDS and disallows 714 (a non-medical item).
        clock.advance(Duration.ofDays(42));
        assertThat(repo.ageing(clock.instant())).anySatisfy(a -> {
            assertThat(a.payerCode()).isEqualTo("SUNSHIELD");
            assertThat(a.overdue30()).isGreaterThanOrEqualTo(new BigDecimal("17460.00"));
        });
        assertThatThrownBy(() -> his.settleClaim(claim.claimNo(), new BigDecimal("15000"), new BigDecimal("1746"),
                "UTR1", null, null, "finance")).hasMessageContaining("714.00 INR was disallowed");
        var settled = his.settleClaim(claim.claimNo(), new BigDecimal("15000"), new BigDecimal("1746"),
                "SBIN0026123456", "BILL_PATIENT", "Attendant food charges not payable", "finance");
        assertThat(settled.status()).isEqualTo("PARTLY_SETTLED");
        assertThat(settled.disallowedAmount()).isEqualByComparingTo("714.00");

        // The disallowance billed to the patient reopens the account.
        assertThat(his.account(ip.id()).balance()).isEqualByComparingTo("714.00");
        assertThat(repo.invoice(fin.id()).orElseThrow().status()).isEqualTo("UNPAID");
        his.collectAtCounter(ip.encounterNo(), "PAYMENT", "UPI", new BigDecimal("714.00"), "UPI-REF-99", "desk");
        assertThat(repo.encounter(ip.id()).orElseThrow().status()).isEqualTo("SETTLED");
    }

    @Test
    void corporateOutpatientNeedsNoPreAuthAndPaysWithinItsCreditLimit() {
        Patient p = his.register(patient("Vikram Shah", "+919811110011"));
        Encounter op = his.openOpVisit(p.uhid(), "CONS-GM", "Dr. Meera Iyer", "desk");
        his.attachCoverage(op.encounterNo(), "ORBITSOFT", "HR/2026/0457", "EMP-2231", new BigDecimal("10000"),
                null, null, "desk");
        assertThatThrownBy(() -> his.requestPreauth(op.encounterNo(), new BigDecimal("1000"), "x", "desk"))
                .hasMessageContaining("no pre-authorisation is needed");
        his.postCharge(op.encounterNo(), "LAB-HBA1C", BigDecimal.ONE, null, null, null, "lab");

        Invoice bill = his.opBill(op.encounterNo(), "desk");
        // corporate rates: consultation 720, HbA1c 540; registration 200 is not payable by the employer
        assertThat(bill.gross()).isEqualByComparingTo("1460.00");
        assertThat(bill.payerAmount()).isEqualByComparingTo("1260.00");
        assertThat(bill.netPayable()).isEqualByComparingTo("200.00");
        assertThat(repo.claimOf(op.id()).orElseThrow().claimAmount()).isEqualByComparingTo("1260.00");
    }

    @Test
    void insuredPatientWithoutApprovalPaysEverything() {
        Patient p = his.register(patient("Gopal Nair", "+919811110012"));
        Encounter ip = his.admit(p.uhid(), "Cardiology", "Dr. Arjun Rao", "GENERAL", "G-7", "desk");
        his.attachCoverage(ip.encounterNo(), "NAVRAKSHA", "NV-1", "M-1", new BigDecimal("200000"), null, null, "desk");
        var pa = his.requestPreauth(ip.encounterNo(), new BigDecimal("20000"), "Chest pain evaluation", "desk");
        his.decidePreauth(pa.preauthNo(), "DENIED", null, null, "Not covered in the first 30 days of the policy", "desk");
        Invoice fin = his.discharge(ip.encounterNo(), "desk");
        assertThat(fin.payerAmount()).isEqualByComparingTo("0");
        assertThat(fin.patientAmount()).isEqualByComparingTo(fin.gross());
        assertThat(repo.claimOf(ip.id())).isEmpty();
    }

    // ------------------------------------------------------------------ packages, discounts, GST

    @Test
    void packageAdmissionBillsThePackagePriceAndOnlyWhatItLeavesOut() {
        Patient p = his.register(patient("Isha Menon", "+919811110020"));
        Encounter ip = his.admit(p.uhid(), "General Surgery", "Dr. Arjun Rao", "SEMI_PRIVATE", "S-4", "desk");
        his.applyPackage(ip.encounterNo(), "PKG-LAP-APPX", "billing");
        assertThatThrownBy(() -> his.applyPackage(ip.encounterNo(), "PKG-CAG", "billing"))
                .hasMessageContaining("already on a package");
        his.postCharge(ip.encounterNo(), "OT-MINOR", BigDecimal.ONE, null, null, null, "ot");
        his.postCharge(ip.encounterNo(), "PHARMACY", BigDecimal.ONE, new BigDecimal("9500"), null, null, "pharmacy");
        his.postCharge(ip.encounterNo(), "IMPLANT", BigDecimal.ONE, new BigDecimal("12000"), "Mesh", null, "ot");
        clock.advance(Duration.ofDays(4));                           // 4 nights on a 3-day package

        Invoice fin = his.discharge(ip.encounterNo(), "desk");
        // package 80,000 + registration 200 + admission file 300 + 4th day (3,500 room + 800 nursing)
        // + pharmacy above 8,000 (1,500) + implant 12,000. Semi-private room is under 5,000: no GST.
        assertThat(fin.gross()).isEqualByComparingTo("98300.00");
        assertThat(repo.lines(fin.id())).anySatisfy(l -> {
            assertThat(l.category()).isEqualTo("PACKAGE");
            assertThat(l.amount()).isEqualByComparingTo("80000");
        });
        assertThat(repo.lines(fin.id())).filteredOn(l -> "OT-MINOR".equals(l.serviceCode())).singleElement()
                .satisfies(l -> assertThat(l.remark()).isEqualTo("In package"));
    }

    @Test
    void aDiscountNeedsAManagerWhoDidNotAskForIt() {
        Patient p = his.register(patient("Ravi Kulkarni", "+919811110021"));
        Encounter op = his.openOpVisit(p.uhid(), "CONS-GM", "Dr. Meera Iyer", "desk");
        his.postCharge(op.encounterNo(), "LAB-HBA1C", BigDecimal.ONE, null, null, null, "lab");
        assertThat(his.account(op.id()).charges()).isEqualByComparingTo("1600.00");   // 200 + 800 + 600

        assertThatThrownBy(() -> his.requestDiscount(op.encounterNo(), "BILL", "PERCENT", new BigDecimal("60"),
                "HARDSHIP", "x", "billing")).hasMessageContaining("above 50%");
        var d = his.requestDiscount(op.encounterNo(), "BILL", "PERCENT", new BigDecimal("20"), "SENIOR_CITIZEN",
                "Age 72, ID checked", "billing");
        assertThat(his.account(op.id()).charges()).isEqualByComparingTo("1600.00");   // nothing until approved
        assertThatThrownBy(() -> his.decideDiscount(d.id(), true, null, "billing"))
                .hasMessageContaining("someone else must approve");
        his.decideDiscount(d.id(), true, "OK as per senior citizen policy", "manager");
        assertThatThrownBy(() -> his.decideDiscount(d.id(), true, null, "manager")).hasMessageContaining("already approved");
        assertThat(his.account(op.id()).charges()).isEqualByComparingTo("1280.00");    // 20% off 1,600

        // and an insured patient gets no hospital discount: the payer's tariff is already negotiated
        assertThatThrownBy(() -> his.attachCoverage(op.encounterNo(), "ORBITSOFT", "HR/1", "E-1", new BigDecimal("5000"),
                null, null, "desk")).hasMessageContaining("has a hospital discount");

        Invoice bill = his.opBill(op.encounterNo(), "desk");
        assertThat(bill.netPayable()).isEqualByComparingTo("1280.00");
        assertThat(repo.lines(bill.id())).anySatisfy(l -> {
            assertThat(l.category()).isEqualTo("DISCOUNT");
            assertThat(l.amount()).isEqualByComparingTo("-320.00");
            assertThat(l.remark()).isEqualTo("Approved by manager");
        });
    }

    @Test
    void cosmeticWorkCarriesGstOnTheBill() {
        Patient p = his.register(patient("Neha Kapoor", "+919811110022"));
        Encounter op = his.openOpVisit(p.uhid(), "CONS-DERM", "Dr. Sana Ali", "desk");
        his.postCharge(op.encounterNo(), "COSM-LASER", BigDecimal.ONE, null, null, null, "derm");
        Invoice bill = his.opBill(op.encounterNo(), "desk");
        assertThat(bill.gross()).isEqualByComparingTo("8180.00");   // 200 + 900 + 6,000 + 9% CGST 540 + 9% SGST 540
        assertThat(repo.lines(bill.id())).filteredOn(l -> "TAX".equals(l.category())).hasSize(2);
    }

    @Test
    void eachStaffRoleSeesOnlyItsOwnDesk() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/approvals").with(user("billing").roles("BILLING"))).andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/approvals").with(user("manager").roles("MANAGER", "BILLING"))).andExpect(status().isOk());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/claims").with(user("billing").roles("BILLING"))).andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/settings").with(user("finance").roles("FINANCE"))).andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/claims/CLM-1/settle")
                        .with(user("insurance").roles("INSURANCE")).with(csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/encounters/OP-1/refund-counter")
                        .with(user("billing").roles("BILLING")).with(csrf()))
                .andExpect(status().isForbidden());
    }

    // ------------------------------------------------------------------ cashier shifts and day end

    @Test
    void aShiftIsClosedBlindAndVerifiedBySomeoneElse() {
        var shift = cashier.open("asha", "OPD counter 1", new BigDecimal("2000"));
        assertThat(shift.shiftNo()).startsWith("SFT-2026-");
        assertThatThrownBy(() -> cashier.open("asha", "OPD counter 2", BigDecimal.ZERO)).hasMessageContaining("already have");

        Encounter a = his.openOpVisit(his.register(patient("Shift One", "+919811110030")).uhid(), "CONS-GM", "Dr. Meera Iyer", "asha");
        his.opBill(a.encounterNo(), "asha");
        his.collectAtCounter(a.encounterNo(), "PAYMENT", "CASH", new BigDecimal("1000.00"), null, "asha");
        Encounter b = his.openOpVisit(his.register(patient("Shift Two", "+919811110031")).uhid(), "CONS-GM", "Dr. Meera Iyer", "asha");
        his.opBill(b.encounterNo(), "asha");
        assertThatThrownBy(() -> his.collectAtCounter(b.encounterNo(), "PAYMENT", "CASH", new BigDecimal("1000.00"), null,
                "ravi")).hasMessageContaining("Open your cash shift");
        his.collectAtCounter(b.encounterNo(), "PAYMENT", "UPI", new BigDecimal("1000.00"), "UPI-77", "asha");

        // drawer: float 2,000 + cash 1,000 = 3,000 expected. A big shortfall is refused without revealing the figure.
        List<Integer> short1500 = List.of(3, 0, 0, 0, 0, 0);
        assertThatThrownBy(() -> cashier.close(shift.shiftNo(), "asha", short1500, null, BigDecimal.ZERO,
                new BigDecimal("1000"), null)).hasMessageContaining("Recount").hasMessageNotContaining("3000");
        assertThatThrownBy(() -> cashier.close(shift.shiftNo(), "ravi", List.of(6, 0, 0, 0, 0, 0), null, BigDecimal.ZERO,
                new BigDecimal("1000"), null)).hasMessageContaining("Only asha");
        // counted 5 x 500 + 2 x 200 + 1 x 50 = 2,950: 50 short, small enough to need no explanation
        var closed = cashier.close(shift.shiftNo(), "asha", List.of(5, 2, 0, 1, 0, 0), null, BigDecimal.ZERO,
                new BigDecimal("1000"), null);
        assertThat(closed.status()).isEqualTo("CLOSED");
        assertThat(closed.expectedCash()).isEqualByComparingTo("3000.00");
        assertThat(closed.declaredCash()).isEqualByComparingTo("2950.00");
        assertThat(closed.variance()).isEqualByComparingTo("-50.00");
        assertThat(closed.denominations()).isEqualTo("500 x 5, 200 x 2, 50 x 1");
        assertThat(shifts.openShift("asha")).isEmpty();

        assertThatThrownBy(() -> cashier.verify(shift.shiftNo(), "asha", "DEP-1", "x")).hasMessageContaining("your own shift");
        assertThatThrownBy(() -> cashier.verify(shift.shiftNo(), "manager", "DEP-1", null)).hasMessageContaining("variance");
        var verified = cashier.verify(shift.shiftNo(), "manager", "HDFC-DEP-55120", "Short 50 recovered from cashier");
        assertThat(verified.status()).isEqualTo("VERIFIED");
        // the database refuses self-verification too
        assertThatThrownBy(() -> jdbc.update("UPDATE cashier_shifts SET verified_by = cashier WHERE shift_no = ?",
                shift.shiftNo())).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        // and a counter receipt without a shift
        assertThatThrownBy(() -> jdbc.update("UPDATE receipts SET shift_id = NULL WHERE mode = 'CASH' AND created_by = 'asha'"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void dayEndReportAddsUpTheDay() throws Exception {
        var shift = cashier.open("meena", "IPD / discharge counter", new BigDecimal("500"));
        Encounter op = his.openOpVisit(his.register(patient("Day End", "+919811110032")).uhid(), "CONS-GM", "Dr. Meera Iyer", "meena");
        his.opBill(op.encounterNo(), "meena");
        his.collectAtCounter(op.encounterNo(), "PAYMENT", "CARD", new BigDecimal("1000.00"), "AUTH-1", "meena");
        var manager = user("manager").roles("MANAGER");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/reports/day").with(manager))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString(shift.shiftNo())))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("shift(s) still open")));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/shifts/" + shift.shiftNo())
                .with(manager)).andExpect(status().isOk());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/shifts/" + shift.shiftNo())
                .with(user("ravi").roles("BILLING"))).andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/shifts")
                .with(user("meena").roles("BILLING"))).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("count the drawer")));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/reports/day")
                .with(user("meena").roles("BILLING"))).andExpect(status().isForbidden());
    }

    // ------------------------------------------------------------------ pages

    @Test
    @WithMockUser(username = "desk", roles = "ADMIN")
    void deskPagesRender() throws Exception {
        Patient p = his.register(patient("Page Test", "+919811110007"));
        Encounter ip = his.admit(p.uhid(), "General Medicine", "Dr. Arjun Rao", "GENERAL", "G-1", "desk");
        Receipt r = his.collectAtCounter(ip.encounterNo(), "ADVANCE", "CASH", new BigDecimal("12500.50"), null, "desk");
        Invoice interim = his.interimBill(ip.encounterNo(), "desk");
        for (String page : List.of("/patients", "/patients?q=Page", "/patients/" + p.uhid(), "/inpatients",
                "/encounters/" + ip.encounterNo(), "/invoices/" + interim.invoiceNo(), "/receipts/" + r.receiptNo(),
                "/tariff", "/claims", "/claims?status=SUBMITTED", "/approvals")) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(page))
                    .andExpect(status().isOk());
        }
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/receipts/" + r.receiptNo()))
                .andExpect(content().string(org.hamcrest.Matchers.containsString(
                        "Rupees Twelve Thousand Five Hundred and Paise Fifty Only")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("12,500.50")));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/encounters/" + ip.encounterNo() + "/charges").with(
                        org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf())
                        .param("serviceCode", "LAB-CBC").param("quantity", "1"))
                .andExpect(status().is3xxRedirection());
        assertThat(codes(ip)).contains("LAB-CBC");
    }

    // ------------------------------------------------------------------ helpers

    private Bill linkAwaitingPayment(java.util.function.Supplier<Bill> request) {
        UUID paymentId = UUID.randomUUID();
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).willReturn(json(201, "{\"id\":\"" + paymentId
                + "\",\"status\":\"PENDING\",\"checkoutUrl\":\"http://localhost:8080/checkout/ck_t\"}")));
        Bill link = request.get();
        dispatcher.sweep();
        Bill after = bills.find(link.id()).orElseThrow();
        assertThat(after.status()).isEqualTo(BillStatus.AWAITING_PAYMENT);
        return after;
    }

    private void capture(Bill link, long seq) throws Exception {
        deliver(event("payment.captured", seq, link, "CAPTURED")).andExpect(status().isOk());
        assertThat(bills.find(link.id()).orElseThrow().status()).isEqualTo(BillStatus.PAID);
    }

    private List<String> codes(Encounter e) {
        return repo.charges(e.id(), false).stream().map(Charge::serviceCode).toList();
    }

    private static NewPatient patient(String name, String phone) {
        return new NewPatient(name, "FEMALE", LocalDate.of(1985, 4, 12), phone, "patient@example.com", "Hyderabad");
    }

    private org.springframework.test.web.servlet.ResultActions deliver(String body) throws Exception {
        long ts = clock.instant().getEpochSecond();
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/hpg/webhooks").content(body).contentType("application/json")
                .header("X-HPG-Event-Id", "x").header("X-HPG-Timestamp", ts)
                .header("X-HPG-Signature", "v1=" + SignatureVerifier.hmacHex(WEBHOOK_SECRET, ts + "." + body)));
    }

    private String event(String type, long seq, Bill bill, String status) {
        return "{\"eventId\":\"evt-" + UUID.randomUUID() + "\",\"type\":\"" + type + "\",\"occurredAt\":\""
                + clock.instant() + "\",\"sequence\":" + seq + ",\"data\":{\"paymentId\":\"" + bill.hpgPaymentId()
                + "\",\"merchantReference\":\"" + bill.billNo() + "\",\"status\":\"" + status
                + "\",\"amount\":{\"amount\":\"" + bill.amount() + "\",\"currency\":\"INR\"}}}";
    }

    private static ResponseDefinitionBuilder json(int status, String body) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body);
    }
}
