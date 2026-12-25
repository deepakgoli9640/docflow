package com.hpg.merchant.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hpg.merchant.support.ApiTestSupport;
import com.hpg.merchant.support.ApiTestSupport.RegisteredMerchant;
import com.hpg.merchant.support.CapturingOnboardingMailer;
import com.hpg.merchant.support.PostgresTestContainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.UUID;

import static com.hpg.merchant.support.ApiTestSupport.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The realistic onboarding flow: register, verify the email with an emailed code, submit KYC (the bank
 * account is checked automatically), operations approve, the merchant becomes ACTIVE.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(PostgresTestContainer.class)
class MerchantOnboardingIT {

    // The legal name used by ApiTestSupport.register: "City Hospital Pvt Ltd".
    private static final String PAN = "AAACC1234K";
    private static final String GSTIN = "29AAACC1234K1Z5";

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper json;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    CapturingOnboardingMailer mailer;

    ApiTestSupport api;

    @BeforeEach
    void setUp() {
        api = new ApiTestSupport(mvc, json);
    }

    record Hospital(RegisteredMerchant m, String email, String token) {
    }

    Hospital register() throws Exception {
        String email = "billing+" + UUID.randomUUID() + "@hospital.example";
        RegisteredMerchant m = api.register(email);
        return new Hospital(m, email, api.token(m.keyId(), m.keySecret()));
    }

    Hospital registerAndVerify() throws Exception {
        Hospital h = register();
        confirm(h, mailer.lastCodeSentTo(h.email())).andExpect(status().isOk());
        return h;
    }

    ResultActions confirm(Hospital h, String code) throws Exception {
        return mvc.perform(post("/api/v1/merchants/me/email-verification/confirm")
                .header(HttpHeaders.AUTHORIZATION, bearer(h.token()))
                .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"" + code + "\"}"));
    }

    ResultActions resend(Hospital h) throws Exception {
        return mvc.perform(post("/api/v1/merchants/me/email-verification")
                .header(HttpHeaders.AUTHORIZATION, bearer(h.token())));
    }

    ObjectNode kyc(String accountNumber, String holder) {
        ObjectNode body = json.createObjectNode();
        body.put("businessType", "PRIVATE_LIMITED");
        body.put("pan", PAN.toLowerCase()); // normalised to upper case by the server
        body.put("gstin", GSTIN);
        body.put("registrationNumber", "KA/BLR/CE/2019/0042");
        body.putObject("authorisedSignatory").put("name", "Dr. Asha Rao").put("designation", "Director");
        body.putObject("bankAccount").put("accountHolderName", holder).put("accountNumber", accountNumber)
                .put("ifsc", "hdfc0001234");
        return body;
    }

    ObjectNode validKyc() {
        return kyc("50100012345678", "CITY HOSPITAL PRIVATE LIMITED");
    }

    ResultActions submitKyc(Hospital h, ObjectNode body) throws Exception {
        return mvc.perform(put("/api/v1/merchants/me/kyc").header(HttpHeaders.AUTHORIZATION, bearer(h.token()))
                .contentType(MediaType.APPLICATION_JSON).content(body.toString()));
    }

    ResultActions ops(String action, UUID id, String reason) throws Exception {
        return mvc.perform(post("/api/v1/admin/merchants/{id}/" + action, id)
                .header(HttpHeaders.AUTHORIZATION, bearer(api.opsToken()))
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"" + reason + "\"}"));
    }

    JsonNode onboarding(Hospital h) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/merchants/me/onboarding")
                        .header(HttpHeaders.AUTHORIZATION, bearer(h.token())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    void allowResendNow(Hospital h) {
        jdbc.update("UPDATE merchant_email_verifications SET last_sent_at = last_sent_at - interval '2 minutes' "
                + "WHERE merchant_id = ?", h.m().id());
    }

    @Test
    void happyPathFromRegistrationToActive() throws Exception {
        Hospital h = register();
        assertThat(mailer.codesSentTo(h.email())).hasSize(1);
        JsonNode start = onboarding(h);
        assertThat(start.get("status").asText()).isEqualTo("PENDING_ACTIVATION");
        assertThat(start.get("nextStep").asText()).isEqualTo("EMAIL_VERIFIED");
        assertThat(start.get("waitingOn").asText()).isEqualTo("MERCHANT");
        assertThat(start.at("/steps/0/done").asBoolean()).isTrue();

        confirm(h, mailer.lastCodeSentTo(h.email())).andExpect(status().isOk())
                .andExpect(jsonPath("$.emailVerified").value(true))
                .andExpect(jsonPath("$.nextStep").value("KYC_SUBMITTED"));

        submitKyc(h, validKyc()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUBMITTED"))
                .andExpect(jsonPath("$.pan").value("AAACC****K"))
                .andExpect(jsonPath("$.gstin").value("29AAACC*****1Z5"))
                .andExpect(jsonPath("$.bankAccount.accountNumber").value("XXXXXX5678"))
                .andExpect(jsonPath("$.bankAccount.ifsc").value("HDFC0001234"))
                .andExpect(jsonPath("$.bankAccount.check.status").value("VERIFIED"));
        JsonNode waiting = onboarding(h);
        assertThat(waiting.get("waitingOn").asText()).isEqualTo("OPERATIONS");
        assertThat(waiting.get("nextStep").asText()).isEqualTo("KYC_APPROVED");

        // Operations' review queue lists it; the reviewer sees PAN and GSTIN in full, never the account number.
        mvc.perform(get("/api/v1/admin/merchants").param("kycStatus", "SUBMITTED").param("size", "100")
                        .header(HttpHeaders.AUTHORIZATION, bearer(api.opsToken())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[?(@.id == '" + h.m().id() + "')].kycStatus").value("SUBMITTED"));
        mvc.perform(get("/api/v1/admin/merchants/{id}/kyc", h.m().id())
                        .header(HttpHeaders.AUTHORIZATION, bearer(api.opsToken())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pan").value(PAN))
                .andExpect(jsonPath("$.gstin").value(GSTIN))
                .andExpect(jsonPath("$.bankAccount.accountNumber").value("XXXXXX5678"));

        // Plain activation is refused while KYC is not approved: approval is the way in.
        ops("activate", h.m().id(), "trying").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ONBOARDING_INCOMPLETE"))
                .andExpect(jsonPath("$.missingSteps[0]").value("KYC_APPROVED"));

        ops("kyc/approve", h.m().id(), "Documents match the registry").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.kycStatus").value("APPROVED"));
        JsonNode done = onboarding(h);
        assertThat(done.get("waitingOn").asText()).isEqualTo("NOBODY");
        assertThat(done.get("steps")).allSatisfy(s -> assertThat(s.get("done").asBoolean()).isTrue());
        assertThat(mailer.decisionsSentTo(h.email()))
                .containsExactly(new CapturingOnboardingMailer.Decision(true, "Documents match the registry"));

        // The activation reached the outbox, so payment-service and the gateway learn about it.
        List<String> statuses = jdbc.queryForList("SELECT payload->'payload'->>'status' FROM outbox_events "
                + "WHERE aggregate_id = ? ORDER BY id", String.class, h.m().id().toString());
        assertThat(statuses).last().isEqualTo("ACTIVE");

        // After approval KYC is frozen.
        submitKyc(h, validKyc()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("KYC_NOT_ALLOWED"));

        List<String> actions = jdbc.queryForList("SELECT action FROM merchant_audit_log WHERE merchant_id = ? ORDER BY id",
                String.class, h.m().id());
        assertThat(actions).containsExactly("MERCHANT_REGISTERED", "EMAIL_VERIFICATION_SENT", "EMAIL_VERIFIED",
                "KYC_SUBMITTED", "KYC_APPROVED", "MERCHANT_STATUS_CHANGED");
    }

    @Test
    void sensitiveKycValuesAreEncryptedAndNeverAudited() throws Exception {
        Hospital h = registerAndVerify();
        submitKyc(h, validKyc()).andExpect(status().isOk());
        String row = jdbc.queryForObject("SELECT pan_enc || ' ' || gstin_enc || ' ' || account_number_enc || ' ' "
                + "|| account_last4 FROM merchant_kyc WHERE merchant_id = ?", String.class, h.m().id());
        assertThat(row).doesNotContain(PAN).doesNotContain("50100012345678").endsWith("5678");
        String audit = jdbc.queryForObject("SELECT string_agg(details::text, ' ') FROM merchant_audit_log "
                + "WHERE merchant_id = ?", String.class, h.m().id());
        assertThat(audit).doesNotContain(PAN).doesNotContain("50100012345678").contains("\"accountLast4\": \"5678\"");
    }

    @Nested
    class EmailVerification {

        @Test
        void kycNeedsAVerifiedEmail() throws Exception {
            Hospital h = register();
            submitKyc(h, validKyc()).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("EMAIL_NOT_VERIFIED"));
        }

        @Test
        void wrongCodesAreCountedAndLockTheCode() throws Exception {
            Hospital h = register();
            String right = mailer.lastCodeSentTo(h.email());
            String wrong = right.equals("000000") ? "111111" : "000000";
            confirm(h, wrong).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.errorCode").value("VERIFICATION_CODE_INVALID"))
                    .andExpect(jsonPath("$.remainingAttempts").value(4));
            // The failed attempt survived the failed request (no rollback).
            assertThat(jdbc.queryForObject("SELECT failed_attempts FROM merchant_email_verifications WHERE merchant_id = ?",
                    Integer.class, h.m().id())).isEqualTo(1);
            for (int i = 0; i < 4; i++) {
                confirm(h, wrong).andExpect(status().isUnprocessableEntity());
            }
            // Locked: even the right code no longer works.
            confirm(h, right).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("VERIFICATION_CODE_LOCKED"));

            allowResendNow(h);
            resend(h).andExpect(status().isOk()).andExpect(jsonPath("$.sentTo").value(h.email()));
            String fresh = mailer.lastCodeSentTo(h.email());
            confirm(h, fresh).andExpect(status().isOk()).andExpect(jsonPath("$.emailVerified").value(true));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM merchant_email_verifications WHERE merchant_id = ?",
                    Integer.class, h.m().id())).isZero();
        }

        @Test
        void expiredCodeIsRefused() throws Exception {
            Hospital h = register();
            jdbc.update("UPDATE merchant_email_verifications SET expires_at = now() - interval '1 second' "
                    + "WHERE merchant_id = ?", h.m().id());
            confirm(h, mailer.lastCodeSentTo(h.email())).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.errorCode").value("VERIFICATION_CODE_EXPIRED"));
        }

        @Test
        void resendIsRateLimitedAndReplacesTheOldCode() throws Exception {
            Hospital h = register();
            String first = mailer.lastCodeSentTo(h.email());
            resend(h).andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.errorCode").value("VERIFICATION_RESEND_TOO_SOON"))
                    .andExpect(jsonPath("$.retryAfterSeconds").isNumber());
            // 1 code at registration + 4 resends = the 5 allowed per hour; the 6th is refused.
            for (int i = 0; i < 4; i++) {
                allowResendNow(h);
                resend(h).andExpect(status().isOk());
            }
            allowResendNow(h);
            resend(h).andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.errorCode").value("VERIFICATION_SEND_LIMIT"));
            assertThat(mailer.codesSentTo(h.email())).hasSize(5);
            String last = mailer.lastCodeSentTo(h.email());
            if (!first.equals(last)) {
                confirm(h, first).andExpect(status().isUnprocessableEntity()); // the old code stopped working
            }
            confirm(h, last).andExpect(status().isOk());
        }

        @Test
        void verifiedEmailCannotAskForMoreCodesAndConfirmIsRepeatable() throws Exception {
            Hospital h = registerAndVerify();
            resend(h).andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("EMAIL_ALREADY_VERIFIED"));
            confirm(h, "123456").andExpect(status().isOk()).andExpect(jsonPath("$.emailVerified").value(true));
        }

        @Test
        void codeMustBeSixDigits() throws Exception {
            confirm(register(), "12ab").andExpect(status().isBadRequest());
        }
    }

    @Nested
    class Kyc {

        @Test
        void bankAccountThatDoesNotExistFailsTheCheckAndBlocksApproval() throws Exception {
            Hospital h = registerAndVerify();
            submitKyc(h, kyc("50100012340000", "City Hospital Pvt Ltd")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.bankAccount.check.status").value("FAILED"));
            assertThat(onboarding(h).get("nextStep").asText()).isEqualTo("BANK_ACCOUNT_VERIFIED");
            ops("kyc/approve", h.m().id(), "looks fine").andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("BANK_ACCOUNT_NOT_VERIFIED"));
        }

        @Test
        void accountInSomeoneElsesNameIsANameMismatch() throws Exception {
            Hospital h = registerAndVerify();
            // The bank reports a different holder for accounts ending 1111.
            submitKyc(h, kyc("50100012341111", "City Hospital Pvt Ltd")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.bankAccount.check.status").value("NAME_MISMATCH"))
                    .andExpect(jsonPath("$.bankAccount.check.registeredName").value("RAMESH KUMAR"));
            // A personal account typed by the hospital does not match its legal name either.
            submitKyc(h, kyc("50100012345678", "Asha Rao")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.bankAccount.check.status").value("NAME_MISMATCH"));
            // Fixed: suffixes and case do not matter.
            submitKyc(h, kyc("50100012345678", "city hospital private limited")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.bankAccount.check.status").value("VERIFIED"));
        }

        @Test
        void gstinMustContainThePan() throws Exception {
            Hospital h = registerAndVerify();
            submitKyc(h, validKyc().put("gstin", "29ZZZZZ9999Z1Z5")).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.errorCode").value("INVALID_KYC_DETAILS"));
        }

        @Test
        void badFormatsAreRejected() throws Exception {
            Hospital h = registerAndVerify();
            submitKyc(h, validKyc().put("pan", "12345")).andExpect(status().isBadRequest());
            ObjectNode badIfsc = validKyc();
            ((ObjectNode) badIfsc.get("bankAccount")).put("ifsc", "HDFC1234567");
            submitKyc(h, badIfsc).andExpect(status().isBadRequest());
        }

        @Test
        void rejectionTellsTheHospitalWhatToFixAndAllowsResubmission() throws Exception {
            Hospital h = registerAndVerify();
            submitKyc(h, validKyc()).andExpect(status().isOk());
            ops("kyc/reject", h.m().id(), "Registration certificate has expired.").andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("PENDING_ACTIVATION"))
                    .andExpect(jsonPath("$.kycStatus").value("REJECTED"));
            JsonNode progress = onboarding(h);
            assertThat(progress.get("nextStep").asText()).isEqualTo("KYC_SUBMITTED");
            assertThat(progress.get("nextAction").asText()).contains("Registration certificate has expired.");
            assertThat(mailer.decisionsSentTo(h.email())).extracting(CapturingOnboardingMailer.Decision::approved)
                    .containsExactly(false);
            // Reviewing twice is refused; resubmitting starts a new review.
            ops("kyc/reject", h.m().id(), "again").andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("KYC_NOT_IN_REVIEW"));
            submitKyc(h, validKyc().put("registrationNumber", "KA/BLR/CE/2024/0042")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("SUBMITTED"))
                    .andExpect(jsonPath("$.reviewNote").doesNotExist());
            ops("kyc/approve", h.m().id(), "Renewed certificate verified").andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ACTIVE"));
        }

        @Test
        void onlyOperationsReviewKyc() throws Exception {
            Hospital h = registerAndVerify();
            submitKyc(h, validKyc()).andExpect(status().isOk());
            mvc.perform(post("/api/v1/admin/merchants/{id}/kyc/approve", h.m().id())
                            .header(HttpHeaders.AUTHORIZATION, bearer(h.token()))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"self-approve\"}"))
                    .andExpect(status().isForbidden());
        }

        @Test
        void kycNotSubmittedYetIs404() throws Exception {
            Hospital h = registerAndVerify();
            mvc.perform(get("/api/v1/merchants/me/kyc").header(HttpHeaders.AUTHORIZATION, bearer(h.token())))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("KYC_NOT_FOUND"));
            ops("kyc/approve", h.m().id(), "nothing to approve").andExpect(status().isNotFound());
        }
    }
}
