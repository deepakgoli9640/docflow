package com.hpg.refund.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.hpg.common.id.Ids;
import com.hpg.common.money.Money;
import com.hpg.events.EventEnvelope;
import com.hpg.events.Topics;
import com.hpg.events.payment.PaymentEventPayload;
import com.hpg.messaging.outbox.OutboxEvent;
import com.hpg.messaging.outbox.OutboxEventRepository;
import com.hpg.refund.application.RefundRecoveryService;
import com.hpg.refund.infrastructure.persistence.RefundablePaymentStore;
import com.hpg.refund.provider.HmacSignatures;
import com.hpg.refund.support.KafkaTestContainer;
import com.hpg.refund.support.PostgresTestContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * refund-service end to end: PaymentCaptured arrives through Kafka, refunds go to a WireMock Razorpay,
 * webhooks and recovery converge them, and refund events land in the outbox.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({PostgresTestContainer.class, KafkaTestContainer.class})
class RefundFlowIT {

    static final WireMockServer razorpay = new WireMockServer(wireMockConfig().dynamicPort());

    static {
        razorpay.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("hpg.refund.razorpay.base-url", razorpay::baseUrl);
        registry.add("hpg.messaging.outbox.relay.enabled", () -> "false"); // assert on the outbox table
    }

    @AfterAll
    static void stop() {
        razorpay.stop();
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper json;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    RefundablePaymentStore refundables;
    @Autowired
    RefundRecoveryService recovery;
    @Autowired
    OutboxEventRepository outbox;
    @Autowired
    com.hpg.refund.infrastructure.persistence.MerchantReplicaStore merchants;

    UUID merchantId;

    @BeforeEach
    void reset() {
        merchantId = UUID.randomUUID();
        razorpay.resetAll();
    }

    RequestPostProcessor merchant() {
        return jwt().jwt(j -> j.claim("mid", merchantId.toString())).authorities(new SimpleGrantedAuthority("ROLE_MERCHANT"));
    }

    /** Publishes PaymentCaptured as payment-service would and waits until refund-service has consumed it. */
    UUID capturedPayment(String amount, String providerPaymentId) throws Exception {
        return capturedPayment(amount, providerPaymentId, Instant.now());
    }

    UUID capturedPayment(String amount, String providerPaymentId, Instant capturedAt) throws Exception {
        UUID paymentId = Ids.newId();
        PaymentEventPayload payload = new PaymentEventPayload(paymentId, merchantId, "BILL-" + paymentId.toString().substring(0, 8),
                Money.inr(amount), "CAPTURED", "PROCESSING", "AUTO", "RAZORPAY", "order_1", providerPaymentId, false,
                null, null, capturedAt, null);
        EventEnvelope<PaymentEventPayload> envelope = new EventEnvelope<>(Ids.newId(), "PaymentCaptured", 1, Instant.now(),
                "payment-service", "Payment", paymentId.toString(), 3, merchantId, "corr", "test", payload);
        String value = json.writeValueAsString(envelope);
        kafka.send(Topics.PAYMENT_EVENTS, paymentId.toString(), value).get();
        kafka.send(Topics.PAYMENT_EVENTS, paymentId.toString(), value).get(); // redelivery must be harmless
        await().atMost(Duration.ofSeconds(60)).until(() -> refundables.find(paymentId).isPresent());
        return paymentId;
    }

    MvcResult refund(UUID paymentId, String amount, String key) throws Exception {
        return mvc.perform(post("/api/v1/refunds").with(merchant()).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentId\":\"" + paymentId + "\",\"amount\":{\"amount\":\"" + amount
                                + "\",\"currency\":\"INR\"},\"reason\":\"partial cover\"}"))
                .andReturn();
    }

    static String refundJson(String id, String status, long paise, String ourId) {
        return """
                {"id":"%s","entity":"refund","amount":%d,"currency":"INR","payment_id":"pay_x",
                 "notes":{"refund_id":"%s"},"receipt":"%s","status":"%s"}""".formatted(id, paise, ourId, ourId, status);
    }

    @Test
    void partialRefundIsProcessedByWebhookAndCannotExceedTheCapturedAmount() throws Exception {
        UUID paymentId = capturedPayment("1000.00", "pay_A");
        razorpay.stubFor(WireMock.post("/v1/payments/pay_A/refund").willReturn(okJson(refundJson("rfnd_A1", "pending", 60000,
                "{{jsonPath request.body '$.receipt'}}")).withTransformers("response-template")));

        MvcResult first = refund(paymentId, "600.00", "key-partial-1");
        assertThat(first.getResponse().getStatus()).isEqualTo(201);
        JsonNode created = json.readTree(first.getResponse().getContentAsString());
        assertThat(created.get("status").asText()).isEqualTo("PROCESSING");
        UUID refundId = UUID.fromString(created.get("id").asText());

        // Replay with the same key: same refund, no second provider call.
        mvc.perform(post("/api/v1/refunds").with(merchant()).header("Idempotency-Key", "key-partial-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentId\":\"" + paymentId + "\",\"amount\":{\"amount\":\"600.00\",\"currency\":\"INR\"},\"reason\":\"partial cover\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(refundId.toString()));
        razorpay.verify(1, postRequestedFor(urlEqualTo("/v1/payments/pay_A/refund")));

        // 600 reserved: only 400 remains.
        MvcResult tooMuch = refund(paymentId, "500.00", "key-partial-2");
        assertThat(tooMuch.getResponse().getStatus()).isEqualTo(422);
        JsonNode problem = json.readTree(tooMuch.getResponse().getContentAsString());
        assertThat(problem.get("errorCode").asText()).isEqualTo("REFUND_EXCEEDS_CAPTURED_AMOUNT");
        assertThat(problem.at("/remainingRefundable/amount").asText()).isEqualTo("400.00");

        // Signed refund.processed webhook completes it.
        String body = "{\"entity\":\"event\",\"event\":\"refund.processed\",\"payload\":{\"refund\":{\"entity\":"
                + refundJson("rfnd_A1", "processed", 60000, refundId.toString()) + "}}}";
        String signature = HmacSignatures.hmacSha256Hex("test_webhook_secret", body.getBytes());
        for (int i = 0; i < 2; i++) { // the duplicate delivery is acknowledged and ignored
            mvc.perform(post("/webhooks/razorpay/refunds").header("X-Razorpay-Signature", signature)
                            .header("X-Razorpay-Event-Id", "evt_refund_A1").contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isOk());
        }
        mvc.perform(post("/webhooks/razorpay/refunds").header("X-Razorpay-Signature", "deadbeef")
                        .header("X-Razorpay-Event-Id", "evt_forged").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/api/v1/refunds/{id}", refundId).with(merchant()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.providerRefundId").value("rfnd_A1"))
                .andExpect(jsonPath("$.statusHistory.length()").value(3));
        var row = refundables.find(paymentId).orElseThrow();
        assertThat(row.refunded()).isEqualTo(Money.inr("600.00"));
        assertThat(row.remainingRefundable()).isEqualTo(Money.inr("400.00"));

        List<OutboxEvent> events = outbox.findByAggregateIdOrderByIdAsc(refundId.toString());
        assertThat(events).extracting(OutboxEvent::getEventType).containsExactly("RefundInitiated", "RefundCompleted");
        assertThat(events).allSatisfy(e -> {
            assertThat(e.getMessageKey()).isEqualTo(paymentId.toString());
            assertThat(e.getTopic()).isEqualTo(Topics.REFUND_EVENTS);
        });
        assertThat(events.get(1).getPayload().at("/payload/refundedTotal/amount").asText()).isEqualTo("600.00");

        // Another merchant cannot see it.
        mvc.perform(get("/api/v1/refunds/{id}", refundId).with(jwt().jwt(j -> j.claim("mid", UUID.randomUUID().toString()))
                        .authorities(new SimpleGrantedAuthority("ROLE_MERCHANT"))))
                .andExpect(status().isNotFound());
    }

    @Test
    void concurrentRefundsNeverExceedTheCapturedAmount() throws Exception {
        UUID paymentId = capturedPayment("1000.00", "pay_C");
        razorpay.stubFor(WireMock.post("/v1/payments/pay_C/refund").willReturn(okJson(refundJson("rfnd_{{randomValue length=8 type='ALPHANUMERIC'}}",
                "processed", 20000, "{{jsonPath request.body '$.receipt'}}")).withTransformers("response-template")));

        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String key = "concurrent-" + i + "-" + paymentId.toString().substring(0, 8);
            Callable<Integer> call = () -> refund(paymentId, "200.00", key).getResponse().getStatus();
            results.add(pool.submit(call));
        }
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : results) {
            statuses.add(f.get());
        }
        pool.shutdown();

        assertThat(statuses).filteredOn(s -> s == 201).hasSize(5);
        assertThat(statuses).filteredOn(s -> s == 422).hasSize(3);
        var row = refundables.find(paymentId).orElseThrow();
        assertThat(row.refunded()).isEqualTo(Money.inr("1000.00"));
        assertThat(row.remainingRefundable()).isEqualTo(Money.inr("0.00"));
    }

    @Test
    void timedOutRefundIsLookedUpBeforeAnyRetry() throws Exception {
        UUID paymentId = capturedPayment("300.00", "pay_T");
        razorpay.stubFor(WireMock.post("/v1/payments/pay_T/refund").willReturn(okJson("{}").withFixedDelay(1500)));

        MvcResult result = refund(paymentId, "300.00", "key-timeout-1");
        JsonNode created = json.readTree(result.getResponse().getContentAsString());
        assertThat(created.get("status").asText()).isEqualTo("UNKNOWN");
        String refundId = created.get("id").asText();

        // The provider did create it: recovery must adopt it, not send a second refund.
        razorpay.stubFor(WireMock.get(urlPathEqualTo("/v1/payments/pay_T/refunds")).willReturn(okJson(
                "{\"entity\":\"collection\",\"count\":1,\"items\":[" + refundJson("rfnd_T1", "processed", 30000, refundId)
                        + "]}")));
        recovery.recover();

        mvc.perform(get("/api/v1/refunds/{id}", refundId).with(merchant()))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.providerRefundId").value("rfnd_T1"));
        razorpay.verify(1, postRequestedFor(urlEqualTo("/v1/payments/pay_T/refund")));
    }

    @Test
    void rejectedRefundReleasesTheReservation() throws Exception {
        UUID paymentId = capturedPayment("250.00", "pay_R");
        razorpay.stubFor(WireMock.post("/v1/payments/pay_R/refund").willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"Payment is not refundable\"}}")));

        JsonNode created = json.readTree(refund(paymentId, "250.00", "key-rejected-1").getResponse().getContentAsString());
        assertThat(created.get("status").asText()).isEqualTo("FAILED");
        assertThat(created.get("failureCode").asText()).isEqualTo("BAD_REQUEST_ERROR");
        assertThat(refundables.find(paymentId).orElseThrow().remainingRefundable()).isEqualTo(Money.inr("250.00"));
        assertThat(outbox.findByAggregateIdOrderByIdAsc(created.get("id").asText()))
                .extracting(OutboxEvent::getEventType).containsExactly("RefundInitiated", "RefundFailed");
    }

    /** Publishes a merchant snapshot and waits until refund-service holds it. */
    void merchantSnapshot(long version, String status, int refundWindowDays) throws Exception {
        merchantSnapshot(version, status, refundWindowDays, null);
    }

    /** @param refundApprovalThreshold {@code null} = no refund needs approval */
    void merchantSnapshot(long version, String status, int refundWindowDays, String refundApprovalThreshold) throws Exception {
        var payload = new com.hpg.events.merchant.MerchantSnapshotPayload(merchantId, version, "City Hospital", status,
                java.util.Set.of("UPI"), "AUTO", Money.inr("1.00"), Money.inr("50000.00"), Money.inr("100000.00"),
                refundApprovalThreshold == null ? null : Money.inr(refundApprovalThreshold), 60, 3,
                refundWindowDays, false, true, Instant.now());
        var envelope = new EventEnvelope<>(Ids.newId(), "MerchantSnapshot", 1, Instant.now(), "merchant-service", "Merchant",
                merchantId.toString(), version, merchantId, null, null, payload);
        kafka.send(Topics.MERCHANT_SNAPSHOTS, merchantId.toString(), json.writeValueAsString(envelope)).get();
        await().atMost(Duration.ofSeconds(60)).until(() -> merchants.find(merchantId)
                .map(m -> m.snapshotVersion() >= version).orElse(false));
    }

    @Test
    void suspendedMerchantCannotRefundAndReactivationRestoresIt() throws Exception {
        UUID paymentId = capturedPayment("400.00", "pay_S");
        razorpay.stubFor(WireMock.post("/v1/payments/pay_S/refund").willReturn(okJson(refundJson("rfnd_S1", "processed", 10000,
                "{{jsonPath request.body '$.receipt'}}")).withTransformers("response-template")));
        merchantSnapshot(1, "SUSPENDED", 180);

        MvcResult blocked = refund(paymentId, "100.00", "key-suspended-1");
        assertThat(blocked.getResponse().getStatus()).isEqualTo(403);
        assertThat(json.readTree(blocked.getResponse().getContentAsString()).get("errorCode").asText())
                .isEqualTo("MERCHANT_SUSPENDED");

        merchantSnapshot(2, "ACTIVE", 180);
        assertThat(refund(paymentId, "100.00", "key-suspended-2").getResponse().getStatus()).isEqualTo(201);
    }

    @Test
    void merchantsOwnRefundWindowApplies() throws Exception {
        merchantSnapshot(1, "ACTIVE", 5);
        UUID old = capturedPayment("300.00", "pay_W", Instant.now().minus(Duration.ofDays(10)));
        MvcResult result = refund(old, "50.00", "key-window-1");
        assertThat(result.getResponse().getStatus()).isEqualTo(422);
        assertThat(json.readTree(result.getResponse().getContentAsString()).get("errorCode").asText())
                .isEqualTo("REFUND_WINDOW_EXPIRED");
        assertThat(json.readTree(result.getResponse().getContentAsString()).get("detail").asText()).contains("5 days");
    }

    @Test
    void webhooksOlderThan48HoursAreAcknowledgedButNotApplied() throws Exception {
        UUID paymentId = capturedPayment("100.00", "pay_O");
        razorpay.stubFor(WireMock.post("/v1/payments/pay_O/refund").willReturn(okJson(refundJson("rfnd_O1", "pending", 5000,
                "{{jsonPath request.body '$.receipt'}}")).withTransformers("response-template")));
        String refundId = json.readTree(refund(paymentId, "50.00", "key-old-webhook").getResponse().getContentAsString())
                .get("id").asText();

        long threeDaysAgo = Instant.now().minus(Duration.ofDays(3)).getEpochSecond();
        String body = "{\"entity\":\"event\",\"event\":\"refund.processed\",\"created_at\":" + threeDaysAgo
                + ",\"payload\":{\"refund\":{\"entity\":" + refundJson("rfnd_O1", "processed", 5000, refundId) + "}}}";
        mvc.perform(post("/webhooks/razorpay/refunds").header("X-Razorpay-Signature",
                                HmacSignatures.hmacSha256Hex("test_webhook_secret", body.getBytes()))
                        .header("X-Razorpay-Event-Id", "evt_replayed_O1").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/refunds/{id}", refundId).with(merchant()))
                .andExpect(jsonPath("$.status").value("PROCESSING"));
    }

    RequestPostProcessor ops() {
        return jwt().jwt(j -> j.subject("ops-alice")).authorities(new SimpleGrantedAuthority("ROLE_OPS"));
    }

    /** A refund at or above the merchant's approval threshold (1000.00 in the tests that use it). */
    String refundAwaitingApproval(UUID paymentId, String key) throws Exception {
        MvcResult result = refund(paymentId, "2000.00", key);
        assertThat(result.getResponse().getStatus()).isEqualTo(202);
        JsonNode created = json.readTree(result.getResponse().getContentAsString());
        assertThat(created.get("status").asText()).isEqualTo("PENDING_APPROVAL");
        return created.get("id").asText();
    }

    @Test
    void aNewerSnapshotChangesTheApprovalThreshold() throws Exception {
        merchantSnapshot(1, "ACTIVE", 180, "1000.00");
        assertThat(merchants.find(merchantId).orElseThrow().refundApprovalThreshold()).isEqualByComparingTo("1000.00");

        merchantSnapshot(2, "ACTIVE", 180, "3000.00");
        assertThat(merchants.find(merchantId).orElseThrow().refundApprovalThreshold()).isEqualByComparingTo("3000.00");

        // Approval turned off: a large refund goes straight to the provider.
        merchantSnapshot(3, "ACTIVE", 180, null);
        assertThat(merchants.find(merchantId).orElseThrow().refundApprovalThreshold()).isNull();
        UUID paymentId = capturedPayment("5000.00", "pay_TH");
        razorpay.stubFor(WireMock.post("/v1/payments/pay_TH/refund").willReturn(okJson(refundJson("rfnd_TH1", "pending",
                400000, "{{jsonPath request.body '$.receipt'}}")).withTransformers("response-template")));
        MvcResult result = refund(paymentId, "4000.00", "key-threshold-off");
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        assertThat(json.readTree(result.getResponse().getContentAsString()).get("status").asText()).isEqualTo("PROCESSING");
    }

    @Test
    void opsApprovalSendsAHeldRefundToTheProvider() throws Exception {
        merchantSnapshot(1, "ACTIVE", 180, "1000.00");
        UUID paymentId = capturedPayment("5000.00", "pay_AP");
        razorpay.stubFor(WireMock.post("/v1/payments/pay_AP/refund").willReturn(okJson(refundJson("rfnd_AP1", "pending",
                200000, "{{jsonPath request.body '$.receipt'}}")).withTransformers("response-template")));

        String refundId = refundAwaitingApproval(paymentId, "key-approve-1");
        razorpay.verify(0, postRequestedFor(urlEqualTo("/v1/payments/pay_AP/refund")));
        // Held, but its amount is already reserved.
        assertThat(refundables.find(paymentId).orElseThrow().remainingRefundable()).isEqualTo(Money.inr("3000.00"));

        // The merchant cannot approve its own refund.
        mvc.perform(post("/api/v1/admin/refunds/{id}/approve", refundId).with(merchant()))
                .andExpect(status().isForbidden());
        razorpay.verify(0, postRequestedFor(urlEqualTo("/v1/payments/pay_AP/refund")));

        mvc.perform(post("/api/v1/admin/refunds/{id}/approve", refundId).with(ops()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSING"))
                .andExpect(jsonPath("$.merchantId").value(merchantId.toString()));
        razorpay.verify(1, postRequestedFor(urlEqualTo("/v1/payments/pay_AP/refund")));

        mvc.perform(get("/api/v1/admin/refunds/{id}", refundId).with(ops()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providerRefundId").value("rfnd_AP1"))
                .andExpect(jsonPath("$.statusHistory[0].to").value("CREATED"))
                .andExpect(jsonPath("$.statusHistory[1].from").value("CREATED"))
                .andExpect(jsonPath("$.statusHistory[1].to").value("PENDING_APPROVAL"))
                .andExpect(jsonPath("$.statusHistory[1].reason").value("at or above the approval threshold of 1000.00"))
                .andExpect(jsonPath("$.statusHistory[2].from").value("PENDING_APPROVAL"))
                .andExpect(jsonPath("$.statusHistory[2].to").value("CREATED"))
                .andExpect(jsonPath("$.statusHistory[2].reason").value("approved by operations"))
                .andExpect(jsonPath("$.statusHistory[3].to").value("PROCESSING"));

        // A second approval is refused and does not send the refund again.
        mvc.perform(post("/api/v1/admin/refunds/{id}/approve", refundId).with(ops()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("REFUND_NOT_PENDING_APPROVAL"));
        razorpay.verify(1, postRequestedFor(urlEqualTo("/v1/payments/pay_AP/refund")));
    }

    @Test
    void opsRejectionFailsAHeldRefundAndReleasesItsAmount() throws Exception {
        merchantSnapshot(1, "ACTIVE", 180, "1000.00");
        UUID paymentId = capturedPayment("5000.00", "pay_RJ");
        String refundId = refundAwaitingApproval(paymentId, "key-reject-1");

        // A reason is required.
        mvc.perform(post("/api/v1/admin/refunds/{id}/reject", refundId).with(ops())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        // The merchant cannot reject either.
        mvc.perform(post("/api/v1/admin/refunds/{id}/reject", refundId).with(merchant())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"no\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/admin/refunds/{id}/reject", refundId).with(ops())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Duplicate of an insurance refund\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureCode").value("REJECTED"))
                .andExpect(jsonPath("$.failureReason").value("Duplicate of an insurance refund"));

        // The hospital sees why, the whole amount is refundable again, and nothing reached the provider.
        mvc.perform(get("/api/v1/refunds/{id}", refundId).with(merchant()))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("Duplicate of an insurance refund"))
                .andExpect(jsonPath("$.statusHistory[*].to").value(
                        org.hamcrest.Matchers.contains("CREATED", "PENDING_APPROVAL", "FAILED")));
        assertThat(refundables.find(paymentId).orElseThrow().remainingRefundable()).isEqualTo(Money.inr("5000.00"));
        razorpay.verify(0, postRequestedFor(urlEqualTo("/v1/payments/pay_RJ/refund")));
        assertThat(outbox.findByAggregateIdOrderByIdAsc(refundId))
                .extracting(OutboxEvent::getEventType).containsExactly("RefundInitiated", "RefundFailed");

        // Once rejected it can be neither approved nor rejected again.
        mvc.perform(post("/api/v1/admin/refunds/{id}/approve", refundId).with(ops()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("REFUND_NOT_PENDING_APPROVAL"));
        mvc.perform(post("/api/v1/admin/refunds/{id}/reject", refundId).with(ops())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"again\"}"))
                .andExpect(status().isConflict());
        razorpay.verify(0, postRequestedFor(urlEqualTo("/v1/payments/pay_RJ/refund")));
    }

    @Test
    void unknownPaymentIsNotYetRefundable() throws Exception {
        MvcResult result = refund(UUID.randomUUID(), "10.00", "key-unknown-1");
        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(json.readTree(result.getResponse().getContentAsString()).get("errorCode").asText())
                .isEqualTo("PAYMENT_NOT_YET_REFUNDABLE");
    }

    @Test
    void requiresIdempotencyKeyAndValidAmount() throws Exception {
        mvc.perform(post("/api/v1/refunds").with(merchant()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentId\":\"" + UUID.randomUUID() + "\",\"amount\":{\"amount\":\"1.00\",\"currency\":\"INR\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("MISSING_IDEMPOTENCY_KEY"));
        mvc.perform(post("/api/v1/refunds").with(merchant()).header("Idempotency-Key", "key-invalid-amount")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentId\":\"" + UUID.randomUUID() + "\",\"amount\":{\"amount\":\"-1.00\",\"currency\":\"INR\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        mvc.perform(post("/api/v1/refunds").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    void disputeEvent(UUID paymentId, UUID disputeId, String type, String status) throws Exception {
        var payload = new com.hpg.events.dispute.DisputeEventPayload(disputeId, paymentId, merchantId, "RAZORPAY",
                "disp_1", "pay_D", Money.inr("1000.00"), null, status, "fraud", "chargeback", null, Instant.now());
        kafka.send(Topics.DISPUTE_EVENTS, paymentId.toString(), json.writeValueAsString(new EventEnvelope<>(Ids.newId(),
                type, 1, Instant.now(), "payment-service", "Dispute", disputeId.toString(), 1, merchantId, "corr", null,
                payload))).get();
    }

    @Test
    void noRefundWhileADisputeIsOpen() throws Exception {
        UUID paymentId = capturedPayment("1000.00", "pay_D");
        UUID disputeId = Ids.newId();
        disputeEvent(paymentId, disputeId, "DisputeOpened", "OPEN");
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            MvcResult r = refund(paymentId, "100.00", "key-disputed-" + UUID.randomUUID());
            assertThat(r.getResponse().getStatus()).isEqualTo(409);
            assertThat(json.readTree(r.getResponse().getContentAsString()).get("errorCode").asText())
                    .isEqualTo("PAYMENT_DISPUTED");
        });
        razorpay.verify(0, postRequestedFor(urlEqualTo("/v1/payments/pay_D/refund")));

        // Decided (won): refunds are possible again.
        disputeEvent(paymentId, disputeId, "DisputeResolved", "WON");
        razorpay.stubFor(WireMock.post("/v1/payments/pay_D/refund").willReturn(okJson(refundJson("rfnd_D1", "pending", 10000,
                "{{jsonPath request.body '$.receipt'}}")).withTransformers("response-template")));
        await().atMost(Duration.ofSeconds(60)).until(() ->
                refund(paymentId, "100.00", "key-after-dispute").getResponse().getStatus() == 201);
    }
}
