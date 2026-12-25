package com.hpg.merchant.infrastructure.mail;

import com.hpg.merchant.application.OnboardingMailer;
import com.hpg.merchant.infrastructure.config.MerchantProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Plain-text onboarding emails over SMTP (Mailpit locally: http://localhost:8025). Failures are logged and
 * swallowed: the hospital can ask for a new code, and KYC decisions are also visible in the dashboard.
 * The code itself is never logged.
 */
@Component
public class SmtpOnboardingMailer implements OnboardingMailer {

    private static final Logger log = LoggerFactory.getLogger(SmtpOnboardingMailer.class);

    private final JavaMailSender mail;
    private final MerchantProperties.Onboarding settings;

    public SmtpOnboardingMailer(JavaMailSender mail, MerchantProperties properties) {
        this.mail = mail;
        this.settings = properties.onboarding();
    }

    @Override
    public void sendVerificationCode(String to, String hospitalName, String code, Duration validFor) {
        send(to, code + " is your HPG verification code",
                "Hello " + hospitalName + ",\n\n"
                        + "Your HPG email verification code is:\n\n    " + code + "\n\n"
                        + "It works for " + validFor.toMinutes() + " minutes. Enter it in the HPG dashboard ("
                        + settings.dashboardUrl() + ") to continue onboarding.\n\n"
                        + "If you did not register a hospital with HPG, ignore this email.\n");
    }

    @Override
    public void sendKycDecision(String to, String hospitalName, boolean approved, String note) {
        if (approved) {
            send(to, "Your hospital is approved on HPG",
                    "Hello " + hospitalName + ",\n\n"
                            + "Your KYC was approved and your account is now ACTIVE. You can take live payments.\n\n"
                            + "Reviewer's note: " + note + "\n\nDashboard: " + settings.dashboardUrl() + "\n");
        } else {
            send(to, "Action needed: your HPG KYC was not approved",
                    "Hello " + hospitalName + ",\n\n"
                            + "We could not approve your KYC yet. Please correct the following and submit again:\n\n"
                            + "    " + note + "\n\nDashboard: " + settings.dashboardUrl() + "\n");
        }
    }

    private void send(String to, String subject, String body) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(settings.mailFrom());
        message.setTo(to);
        message.setSubject(subject);
        message.setText(body);
        try {
            mail.send(message);
            log.info("Onboarding email sent subject=\"{}\"", subject.replaceAll("\\d{6}", "******"));
        } catch (MailException e) {
            log.warn("Onboarding email could not be sent: {}", e.getMessage());
        }
    }
}
