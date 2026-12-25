package com.hpg.merchant.support;

import com.hpg.merchant.application.OnboardingMailer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Replaces SMTP in tests and remembers what would have been emailed, so tests can read the codes. */
public class CapturingOnboardingMailer implements OnboardingMailer {

    public record Decision(boolean approved, String note) {
    }

    private final Map<String, List<String>> codes = new ConcurrentHashMap<>();
    private final Map<String, List<Decision>> decisions = new ConcurrentHashMap<>();

    @Override
    public void sendVerificationCode(String to, String hospitalName, String code, Duration validFor) {
        codes.computeIfAbsent(to, k -> new CopyOnWriteArrayList<>()).add(code);
    }

    @Override
    public void sendKycDecision(String to, String hospitalName, boolean approved, String note) {
        decisions.computeIfAbsent(to, k -> new CopyOnWriteArrayList<>()).add(new Decision(approved, note));
    }

    public List<String> codesSentTo(String email) {
        return codes.getOrDefault(email.toLowerCase(), List.of());
    }

    public String lastCodeSentTo(String email) {
        List<String> sent = codesSentTo(email);
        if (sent.isEmpty()) {
            throw new AssertionError("No verification code was emailed to " + email);
        }
        return sent.getLast();
    }

    public List<Decision> decisionsSentTo(String email) {
        return decisions.getOrDefault(email.toLowerCase(), List.of());
    }
}
