package com.cityhospital.billing;

import com.cityhospital.billing.bill.Bill;
import com.cityhospital.billing.bill.BillRepository;
import com.cityhospital.billing.bill.BillService;
import com.cityhospital.billing.bill.BillStatus;
import com.cityhospital.billing.bill.NewBill;
import com.cityhospital.billing.bill.Refund;
import com.cityhospital.billing.fault.Fault;
import com.cityhospital.billing.fault.FaultSwitches;
import com.cityhospital.billing.hpg.ConnectionService;
import com.cityhospital.billing.outbox.Attempt;
import com.cityhospital.billing.outbox.Dispatcher;
import com.cityhospital.billing.outbox.OutboundRequest;
import com.cityhospital.billing.outbox.OutboxRepository;
import com.cityhospital.billing.recon.ReconRepository;
import com.cityhospital.billing.recon.ReconciliationService;
import com.cityhospital.billing.sync.StatusPoller;
import com.cityhospital.billing.webhook.SignatureVerifier;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The billing system against a fake HPG (WireMock) and a real Postgres. Background jobs are off; each test
 * drives the dispatcher, poller and reconciliation directly so the order of events is exact.
 */
@SpringBootTest(properties = {
        "billing.scheduling-enabled=false",
        "billing.read-timeout=1s",
        "billing.dispatch.max-attempts=3",
        "billing.dispatch.base-backoff=1ms",
        "billing.dispatch.max-backoff=5ms",
        "billing.data-dir=target/test-data",
        "billing.public-url=http://billing.test"})
@AutoConfigureMockMvc
class BillingFlowIT {

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    static final WireMockServer HPG = new WireMockServer(wireMockConfig().dynamicPort());
    static final String WEBHOOK_SECRET = "whsec_it";

    static {
        POSTGRES.start();
        HPG.start();
    }

    @AfterAll
    static void stop() {
        HPG.stop();
    }

    @Autowired BillService billService;
    @Autowired BillRepository bills;
    @Autowired OutboxRepository outbox;
    @Autowired Dispatcher dispatcher;
    @Autowired StatusPoller poller;
    @Autowired ReconciliationService reconciliation;
    @Autowired ReconRepository recon;
    @Autowired ConnectionService connections;
    @Autowired FaultSwitches faults;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;

    @BeforeEach
    void connect() {
        HPG.resetAll();
        for (Fault f : Fault.values()) {
            faults.set(f, false);
        }
        HPG.stubFor(post(urlEqualTo("/oauth2/token")).willReturn(json(200,
                "{\"access_token\":\"tok\",\"token_type\":\"Bearer\",\"expires_in\":900}")));
        HPG.stubFor(get(urlEqualTo("/api/v1/merchants/me")).willReturn(json(200,
                "{\"id\":\"" + UUID.randomUUID() + "\",\"legalName\":\"City Hospital Pvt Ltd\",\"status\":\"ACTIVE\"}")));
        connections.save(HPG.baseUrl(), "hpgk_test", "secret", WEBHOOK_SECRET);
        // Every test starts from an empty outbox, so a sweep only sends that test's requests.
        jdbc.update("UPDATE hpg_requests SET status = 'SUCCEEDED' WHERE status = 'PENDING'");
    }

    // ------------------------------------------------------------------ sending payment requests

    @Test
    void createsThePaymentAndStoresTheCheckoutLink() {
        UUID paymentId = UUID.randomUUID();
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).willReturn(payment(201, paymentId, "PENDING", false)));
        Bill bill = billService.create(newBill("1500.00"));

        dispatcher.sweep();

        Bill after = bills.find(bill.id()).orElseThrow();
        assertThat(after.status()).isEqualTo(BillStatus.AWAITING_PAYMENT);
        assertThat(after.hpgPaymentId()).isEqualTo(paymentId);
        assertThat(after.checkoutUrl()).contains("/checkout/");
        LoggedRequest sent = HPG.findAll(postRequestedFor(urlEqualTo("/api/v1/payments"))).getFirst();
        assertThat(sent.getHeader("Authorization")).isEqualTo("Bearer tok");
        assertThat(sent.getHeader("Idempotency-Key")).isEqualTo(request(bill).idempotencyKey());
        assertThat(sent.getBodyAsString()).contains("\"merchantReference\":\"" + bill.billNo() + "\"")
                .contains("\"amount\":\"1500.00\"").contains("\"returnUrl\":\"http://billing.test/payments/return?bill=");
    }

    @Test
    void aTimedOutRequestIsRetriedWithTheSameKeyAndHpgReplaysIt() throws Exception {
        UUID paymentId = UUID.randomUUID();
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).inScenario("slow").whenScenarioStateIs("Started")
                .willReturn(payment(201, paymentId, "PENDING", false).withFixedDelay(1500))
                .willSetStateTo("replay"));
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).inScenario("slow").whenScenarioStateIs("replay")
                .willReturn(payment(201, paymentId, "PENDING", true)));
        Bill bill = billService.create(newBill("2000.00"));

        dispatcher.sweep();   // times out (outcome unknown), then, after the (tiny test) backoff, retries with the same key

        List<LoggedRequest> sent = HPG.findAll(postRequestedFor(urlEqualTo("/api/v1/payments")));
        assertThat(sent).hasSize(2);
        assertThat(sent).extracting(r -> r.getHeader("Idempotency-Key")).containsOnly(request(bill).idempotencyKey());
        assertThat(attempts(bill)).extracting(Attempt::outcome).containsExactly("TIMEOUT", "REPLAYED");
        assertThat(bills.find(bill.id()).orElseThrow().hpgPaymentId()).isEqualTo(paymentId);
    }

    @Test
    void loseFirstResponseFaultShowsTheReplay() throws Exception {
        UUID paymentId = UUID.randomUUID();
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).inScenario("lost").whenScenarioStateIs("Started")
                .willReturn(payment(201, paymentId, "PENDING", false)).willSetStateTo("again"));
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).inScenario("lost").whenScenarioStateIs("again")
                .willReturn(payment(201, paymentId, "PENDING", true)));
        faults.set(Fault.LOSE_FIRST_RESPONSE, true);
        Bill bill = billService.create(newBill("300.00"));

        dispatcher.sweep();
        Thread.sleep(20);
        dispatcher.sweep();

        assertThat(attempts(bill)).extracting(Attempt::outcome, Attempt::fault)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("TIMEOUT", "LOSE_FIRST_RESPONSE"),
                        org.assertj.core.groups.Tuple.tuple("REPLAYED", null));
        assertThat(bills.find(bill.id()).orElseThrow().status()).isEqualTo(BillStatus.AWAITING_PAYMENT);
    }

    @Test
    void aDuplicatePaymentAnswerLinksTheExistingPayment() {
        UUID existing = UUID.randomUUID();
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).willReturn(json(409,
                "{\"errorCode\":\"DUPLICATE_PAYMENT\",\"detail\":\"A live payment already exists\",\"existingPaymentId\":\""
                        + existing + "\"}")));
        HPG.stubFor(get(urlEqualTo("/api/v1/payments/" + existing)).willReturn(payment(200, existing, "PENDING", false)));
        Bill bill = billService.create(newBill("750.00"));

        dispatcher.sweep();

        Bill after = bills.find(bill.id()).orElseThrow();
        assertThat(after.hpgPaymentId()).isEqualTo(existing);
        assertThat(after.status()).isEqualTo(BillStatus.AWAITING_PAYMENT);
        assertThat(request(bill).status()).isEqualTo(OutboundRequest.SUCCEEDED);
        assertThat(bills.history(bill.id())).anySatisfy(h -> assertThat(h.note()).contains("DUPLICATE_PAYMENT"));
    }

    @Test
    void aBusinessRefusalIsNotRetried() {
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).willReturn(json(422,
                "{\"errorCode\":\"AMOUNT_ABOVE_LIMIT\",\"detail\":\"Above the hospital's limit\"}")));
        Bill bill = billService.create(newBill("99999.00"));

        dispatcher.sweep();
        dispatcher.sweep();

        HPG.verify(1, postRequestedFor(urlEqualTo("/api/v1/payments")));
        assertThat(bills.find(bill.id()).orElseThrow().status()).isEqualTo(BillStatus.REQUEST_REJECTED);
        assertThat(request(bill).lastErrorCode()).isEqualTo("AMOUNT_ABOVE_LIMIT");
    }

    @Test
    void serverErrorsAreRetriedThenParkedAndAManualRetryUsesTheSameKey() throws Exception {
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).willReturn(json(503,
                "{\"errorCode\":\"SERVICE_UNAVAILABLE\",\"detail\":\"down\"}")));
        Bill bill = billService.create(newBill("400.00"));
        for (int i = 0; i < 3; i++) {
            dispatcher.sweep();
            Thread.sleep(20);
        }
        assertThat(request(bill).status()).isEqualTo(OutboundRequest.FAILED);
        assertThat(bills.find(bill.id()).orElseThrow().status()).isEqualTo(BillStatus.SEND_FAILED);

        UUID paymentId = UUID.randomUUID();
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).willReturn(payment(201, paymentId, "PENDING", false)));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/outbox/" + request(bill).id() + "/retry")
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic("desk", "desk")))
                .andExpect(status().isOk());
        Thread.sleep(300); // the retry is kicked asynchronously
        dispatcher.sweep();

        assertThat(HPG.findAll(postRequestedFor(urlEqualTo("/api/v1/payments"))))
                .extracting(r -> r.getHeader("Idempotency-Key")).containsOnly(request(bill).idempotencyKey());
        assertThat(bills.find(bill.id()).orElseThrow().status()).isEqualTo(BillStatus.AWAITING_PAYMENT);
    }

    @Test
    void aNewPaymentForAFailedBillGetsANewKey() {
        UUID first = UUID.randomUUID();
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).willReturn(payment(201, first, "PENDING", false)));
        Bill bill = billService.create(newBill("650.00"));
        dispatcher.sweep();
        billService.applyPayment(bill.id(), first, "FAILED", 3L, null, "WEBHOOK", null);

        billService.requestPaymentAgain(bill.billNo());
        dispatcher.sweep();

        List<OutboundRequest> requests = outbox.forBill(bill.id());
        assertThat(requests).hasSize(2);
        assertThat(requests.get(0).idempotencyKey()).isNotEqualTo(requests.get(1).idempotencyKey());
    }

    // ------------------------------------------------------------------ webhooks

    @Nested
    class Webhooks {

        @Test
        void aSignedCaptureMarksTheBillPaidOnceEvenIfDeliveredTwice() throws Exception {
            Bill bill = awaiting("1200.00");
            String body = event("evt-" + UUID.randomUUID(), "payment.captured", 5, bill, "CAPTURED");

            deliver(body, sign(body)).andExpect(status().isOk()).andExpect(content().string("APPLIED"));
            deliver(body, sign(body)).andExpect(status().isOk()).andExpect(content().string("DUPLICATE"));

            Bill after = bills.find(bill.id()).orElseThrow();
            assertThat(after.status()).isEqualTo(BillStatus.PAID);
            assertThat(after.paidAt()).isNotNull();
            assertThat(after.lastPaymentSequence()).isEqualTo(5L);
        }

        @Test
        void anOlderEventDoesNotOverwriteANewerOne() throws Exception {
            Bill bill = awaiting("1300.00");
            String captured = event("evt-" + UUID.randomUUID(), "payment.captured", 6, bill, "CAPTURED");
            String authorized = event("evt-" + UUID.randomUUID(), "payment.authorized", 4, bill, "AUTHORIZED");

            deliver(captured, sign(captured)).andExpect(content().string("APPLIED"));
            deliver(authorized, sign(authorized)).andExpect(status().isOk()).andExpect(content().string("STALE"));

            assertThat(bills.find(bill.id()).orElseThrow().status()).isEqualTo(BillStatus.PAID);
        }

        @Test
        void badOrOldSignaturesAreRejected() throws Exception {
            Bill bill = awaiting("1400.00");
            String body = event("evt-" + UUID.randomUUID(), "payment.captured", 2, bill, "CAPTURED");
            long ts = Instant.now().getEpochSecond();
            String forged = "v1=" + SignatureVerifier.hmacHex("not-the-secret", ts + "." + body);
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/hpg/webhooks").content(body).contentType("application/json")
                            .header("X-HPG-Timestamp", ts).header("X-HPG-Signature", forged))
                    .andExpect(status().isUnauthorized());
            long old = ts - 600;
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/hpg/webhooks").content(body).contentType("application/json")
                            .header("X-HPG-Timestamp", old)
                            .header("X-HPG-Signature", "v1=" + SignatureVerifier.hmacHex(WEBHOOK_SECRET, old + "." + body)))
                    .andExpect(status().isUnauthorized());
            assertThat(bills.find(bill.id()).orElseThrow().status()).isEqualTo(BillStatus.AWAITING_PAYMENT);
        }

        @Test
        void aRefundIsSentAndCompletedByWebhook() throws Exception {
            Bill bill = awaiting("1000.00");
            String captured = event("evt-" + UUID.randomUUID(), "payment.captured", 3, bill, "CAPTURED");
            deliver(captured, sign(captured));
            UUID hpgRefundId = UUID.randomUUID();
            HPG.stubFor(post(urlEqualTo("/api/v1/refunds")).willReturn(json(201,
                    "{\"id\":\"" + hpgRefundId + "\",\"status\":\"PROCESSING\"}")));

            Refund refund = billService.requestRefund(bill.billNo(), new BigDecimal("400.00"), "Insurance paid part");
            dispatcher.sweep();
            assertThat(bills.findRefund(refund.id()).orElseThrow().hpgRefundId()).isEqualTo(hpgRefundId);
            assertThat(HPG.findAll(postRequestedFor(urlEqualTo("/api/v1/refunds"))).getFirst().getBodyAsString())
                    .contains("\"paymentId\":\"" + bill.hpgPaymentId() + "\"").contains("\"amount\":\"400.00\"");

            String done = "{\"eventId\":\"evt-" + UUID.randomUUID() + "\",\"type\":\"refund.completed\",\"sequence\":3,"
                    + "\"data\":{\"refundId\":\"" + hpgRefundId + "\",\"paymentId\":\"" + bill.hpgPaymentId()
                    + "\",\"status\":\"COMPLETED\",\"amount\":{\"amount\":\"400.00\",\"currency\":\"INR\"}}}";
            deliver(done, sign(done)).andExpect(content().string("APPLIED"));

            Bill after = bills.find(bill.id()).orElseThrow();
            assertThat(after.status()).isEqualTo(BillStatus.PARTIALLY_REFUNDED);
            assertThat(after.refundedAmount()).isEqualByComparingTo("400.00");
        }

        @Test
        void refundsCannotExceedWhatIsLeft() throws Exception {
            Bill bill = awaiting("500.00");
            String captured = event("evt-" + UUID.randomUUID(), "payment.captured", 3, bill, "CAPTURED");
            deliver(captured, sign(captured));
            billService.requestRefund(bill.billNo(), new BigDecimal("300.00"), "first");
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                            billService.requestRefund(bill.billNo(), new BigDecimal("250.00"), "second"))
                    .hasMessageContaining("Only 200.00 INR can still be refunded");
        }
    }

    // ------------------------------------------------------------------ polling and reconciliation

    @Test
    void pollingCatchesAPaymentWhoseWebhookNeverCame() {
        Bill bill = awaiting("800.00");
        HPG.stubFor(get(urlEqualTo("/api/v1/payments/" + bill.hpgPaymentId()))
                .willReturn(payment(200, bill.hpgPaymentId(), "CAPTURED", false)));
        jdbc.update("UPDATE bills SET updated_at = now() - interval '5 minutes' WHERE id = ?", bill.id());

        poller.pollStale();

        assertThat(bills.find(bill.id()).orElseThrow().status()).isEqualTo(BillStatus.PAID);
    }

    @Test
    void reconciliationFixesFinalStatusesAndFlagsUnknownPayments() {
        Bill bill = awaiting("900.00");
        UUID stranger = UUID.randomUUID();
        HPG.stubFor(get(urlPathEqualTo("/api/v1/payments")).willReturn(json(200, "{\"content\":["
                + paymentJson(bill.hpgPaymentId(), bill.billNo(), "CAPTURED", "900.00") + ","
                + paymentJson(stranger, "POSTMAN-123", "CAPTURED", "50.00")
                + "],\"page\":{\"number\":0,\"size\":100,\"totalElements\":2,\"totalPages\":1}}")));

        UUID run = reconciliation.lastHours(1);

        assertThat(bills.find(bill.id()).orElseThrow().status()).isEqualTo(BillStatus.PAID);
        assertThat(recon.items(run)).extracting(ReconRepository.Item::kind, ReconRepository.Item::fixed)
                .contains(org.assertj.core.groups.Tuple.tuple("STATUS_MISMATCH", true),
                        org.assertj.core.groups.Tuple.tuple("UNKNOWN_PAYMENT", false));
    }

    // ------------------------------------------------------------------ pages render

    @Test
    @WithMockUser(roles = "ADMIN")
    void deskPagesRender() throws Exception {
        Bill bill = awaiting("100.00");
        for (String page : List.of("/bills", "/bills/" + bill.billNo(), "/outbox", "/webhooks", "/reconciliation",
                "/settings")) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(page))
                    .andExpect(status().isOk());
        }
        reconciliation.lastHours(1);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/reconciliation"))
                .andExpect(status().isOk());
    }

    @Test
    void theReturnPageIsPublicAndAsksHpg() throws Exception {
        Bill bill = awaiting("110.00");
        HPG.stubFor(get(urlEqualTo("/api/v1/payments/" + bill.hpgPaymentId()))
                .willReturn(payment(200, bill.hpgPaymentId(), "CAPTURED", false)));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/payments/return")
                        .param("bill", bill.billNo()))
                .andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("Payment received")));
    }

    @Test
    void deskNeedsALogin() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/bills"))
                .andExpect(status().is3xxRedirection());
    }

    // ------------------------------------------------------------------ helpers

    private Bill awaiting(String amount) {
        UUID paymentId = UUID.randomUUID();
        HPG.stubFor(post(urlEqualTo("/api/v1/payments")).willReturn(payment(201, paymentId, "PENDING", false)));
        Bill bill = billService.create(newBill(amount));
        dispatcher.sweep();
        return bills.find(bill.id()).orElseThrow();
    }

    private static NewBill newBill(String amount) {
        return new NewBill("Asha Rao", "asha@example.com", "+919800001234", "Consultation", new BigDecimal(amount));
    }

    private OutboundRequest request(Bill bill) {
        return outbox.forBill(bill.id()).getLast();
    }

    private List<Attempt> attempts(Bill bill) {
        return outbox.attempts(request(bill).id());
    }

    private org.springframework.test.web.servlet.ResultActions deliver(String body, String[] sig) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/hpg/webhooks").content(body).contentType("application/json")
                .header("X-HPG-Event-Id", "x").header("X-HPG-Timestamp", sig[0]).header("X-HPG-Signature", sig[1]));
    }

    private static String[] sign(String body) {
        long ts = Instant.now().getEpochSecond();
        return new String[] {String.valueOf(ts), "v1=" + SignatureVerifier.hmacHex(WEBHOOK_SECRET, ts + "." + body)};
    }

    private static String event(String id, String type, long seq, Bill bill, String status) {
        return "{\"eventId\":\"" + id + "\",\"type\":\"" + type + "\",\"occurredAt\":\"" + Instant.now() + "\",\"sequence\":"
                + seq + ",\"data\":{\"paymentId\":\"" + bill.hpgPaymentId() + "\",\"merchantReference\":\"" + bill.billNo()
                + "\",\"status\":\"" + status + "\",\"amount\":{\"amount\":\"" + bill.amount() + "\",\"currency\":\"INR\"}}}";
    }

    private static String paymentJson(UUID id, String ref, String status, String amount) {
        return "{\"id\":\"" + id + "\",\"merchantReference\":\"" + ref + "\",\"status\":\"" + status
                + "\",\"amount\":{\"amount\":\"" + amount + "\",\"currency\":\"INR\"},"
                + "\"checkoutUrl\":\"http://localhost:8080/checkout/ck_test\"}";
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder payment(int status, UUID id,
            String paymentStatus, boolean replayed) {
        var r = json(status, paymentJson(id, "ignored", paymentStatus, "1.00"));
        return replayed ? r.withHeader("Idempotent-Replayed", "true") : r;
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder json(int status, String body) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body);
    }
}
