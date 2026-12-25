package com.hpg.merchant.application;

import com.hpg.common.error.BusinessException;
import com.hpg.merchant.domain.AuditAction;
import com.hpg.merchant.domain.EmailVerification;
import com.hpg.merchant.domain.Merchant;
import com.hpg.merchant.domain.MerchantErrorCode;
import com.hpg.merchant.infrastructure.config.MerchantProperties;
import com.hpg.merchant.infrastructure.persistence.EmailVerificationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Proves the hospital controls its contact email: a 6-digit code is emailed and must be typed back.
 *
 * <p>Brute force is not possible: each code allows {@code max-code-attempts} wrong guesses (5 of a million),
 * expires after {@code code-ttl}, and new codes are rate limited. Only a bcrypt hash of the code is stored.
 */
@Service
public class EmailVerificationService {

    private static final Logger log = LoggerFactory.getLogger(EmailVerificationService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final EmailVerificationRepository verifications;
    private final MerchantLookup lookup;
    private final PasswordEncoder passwordEncoder;
    private final OnboardingMailer mailer;
    private final AuditLogger audit;
    private final MerchantProperties.Onboarding settings;
    private final Clock clock;

    public EmailVerificationService(EmailVerificationRepository verifications, MerchantLookup lookup,
            PasswordEncoder passwordEncoder, OnboardingMailer mailer, AuditLogger audit,
            MerchantProperties properties, Clock clock) {
        this.verifications = verifications;
        this.lookup = lookup;
        this.passwordEncoder = passwordEncoder;
        this.mailer = mailer;
        this.audit = audit;
        this.settings = properties.onboarding();
        this.clock = clock;
    }

    /** Part of registration: the first code goes out as soon as the merchant row is committed. */
    @Transactional(propagation = Propagation.MANDATORY)
    public VerificationSent startForNewMerchant(Merchant merchant) {
        Instant now = clock.instant();
        String code = newCode();
        verifications.save(EmailVerification.first(merchant.getId(), passwordEncoder.encode(code), now,
                settings.codeTtl()));
        return sendAfterCommit(merchant, code, now);
    }

    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional
    public VerificationSent resend(UUID merchantId) {
        Merchant merchant = lookup.requireForUpdate(merchantId); // one request at a time per merchant
        requireNotVerified(merchant);
        Instant now = clock.instant();
        String code = newCode();
        EmailVerification verification = verifications.findById(merchantId).orElse(null);
        if (verification == null) {
            // Registered before email verification existed, or the row was removed: start afresh.
            verifications.save(EmailVerification.first(merchantId, passwordEncoder.encode(code), now,
                    settings.codeTtl()));
        } else {
            verification.requireCanResend(now, settings.resendCooldown(), settings.maxCodesPerWindow(),
                    settings.codeWindow());
            verification.reissue(passwordEncoder.encode(code), now, settings.codeTtl(), settings.codeWindow());
        }
        return sendAfterCommit(merchant, code, now);
    }

    /**
     * Checks the code. A wrong code is counted even though the request fails, so the transaction must
     * commit on {@link BusinessException}: otherwise an attacker could guess forever.
     */
    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional(noRollbackFor = BusinessException.class)
    public Merchant confirm(UUID merchantId, String code) {
        Merchant merchant = lookup.requireForUpdate(merchantId);
        if (merchant.isEmailVerified()) {
            return merchant; // repeating a successful confirmation is harmless
        }
        EmailVerification verification = verifications.findById(merchantId).orElseThrow(() ->
                new BusinessException(MerchantErrorCode.VERIFICATION_CODE_EXPIRED, "Request a new code."));
        Instant now = clock.instant();
        int maxAttempts = settings.maxCodeAttempts();
        if (verification.isLocked(maxAttempts)) {
            throw new BusinessException(MerchantErrorCode.VERIFICATION_CODE_LOCKED,
                    "This code was entered wrongly " + maxAttempts + " times. Request a new code.");
        }
        if (verification.isExpired(now)) {
            throw new BusinessException(MerchantErrorCode.VERIFICATION_CODE_EXPIRED,
                    "The code expired at " + verification.getExpiresAt() + ". Request a new code.");
        }
        if (!passwordEncoder.matches(code, verification.getCodeHash())) {
            int remaining = verification.recordFailedAttempt(maxAttempts);
            audit.record(merchantId, AuditAction.EMAIL_VERIFICATION_FAILED, Map.of("remainingAttempts", remaining));
            throw new BusinessException(MerchantErrorCode.VERIFICATION_CODE_INVALID,
                    remaining == 0 ? "Wrong code. No attempts left; request a new code."
                            : "Wrong code. " + remaining + " attempt(s) left.",
                    Map.of("remainingAttempts", remaining));
        }
        merchant.markEmailVerified(now);
        verifications.delete(verification);
        audit.record(merchantId, AuditAction.EMAIL_VERIFIED, Map.of("email", merchant.getContactEmail()));
        log.info("Merchant email verified merchantId={}", merchantId);
        return merchant;
    }

    private VerificationSent sendAfterCommit(Merchant merchant, String code, Instant now) {
        audit.record(merchant.getId(), AuditAction.EMAIL_VERIFICATION_SENT,
                Map.of("email", merchant.getContactEmail()));
        String to = merchant.getContactEmail();
        String name = merchant.getDisplayName();
        AfterCommit.run(() -> mailer.sendVerificationCode(to, name, code, settings.codeTtl()));
        return new VerificationSent(to, now.plus(settings.codeTtl()), settings.resendCooldown().toSeconds());
    }

    private static void requireNotVerified(Merchant merchant) {
        if (merchant.isEmailVerified()) {
            throw new BusinessException(MerchantErrorCode.EMAIL_ALREADY_VERIFIED,
                    merchant.getContactEmail() + " is already verified.");
        }
    }

    static String newCode() {
        return String.format("%06d", RANDOM.nextInt(1_000_000));
    }
}
