package com.hpg.merchant.application;

import com.hpg.merchant.domain.AuditAction;
import com.hpg.merchant.domain.KycStatus;
import com.hpg.merchant.domain.Merchant;
import com.hpg.merchant.domain.MerchantConfiguration;
import com.hpg.merchant.domain.MerchantErrorCode;
import com.hpg.merchant.domain.MerchantStatus;
import com.hpg.merchant.domain.OnboardingStep;
import com.hpg.common.error.BusinessException;
import com.hpg.merchant.infrastructure.persistence.MerchantConfigurationRepository;
import com.hpg.merchant.infrastructure.persistence.MerchantRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Registration and the merchant lifecycle (activate / suspend / deactivate). KYC lives in {@link KycService}. */
@Service
public class MerchantOnboardingService {

    private static final Logger log = LoggerFactory.getLogger(MerchantOnboardingService.class);

    private final MerchantRepository merchants;
    private final MerchantConfigurationRepository configurations;
    private final MerchantLookup lookup;
    private final ApiKeyService apiKeys;
    private final MerchantConfigurationService configurationService;
    private final AuditLogger audit;
    private final MerchantSnapshots snapshots;
    private final EmailVerificationService emailVerification;

    public MerchantOnboardingService(MerchantRepository merchants, MerchantConfigurationRepository configurations,
            MerchantLookup lookup, ApiKeyService apiKeys, MerchantConfigurationService configurationService,
            AuditLogger audit, MerchantSnapshots snapshots, EmailVerificationService emailVerification) {
        this.merchants = merchants;
        this.configurations = configurations;
        this.lookup = lookup;
        this.apiKeys = apiKeys;
        this.configurationService = configurationService;
        this.audit = audit;
        this.snapshots = snapshots;
        this.emailVerification = emailVerification;
    }

    /**
     * Self-registration. The merchant starts in PENDING_ACTIVATION and receives its first API key and
     * webhook secret in the response, so it can log in, verify its email, submit KYC and build its
     * integration while ops reviews it. A verification code is emailed once the registration commits.
     */
    @Transactional
    public RegistrationResult register(RegisterMerchantCommand command) {
        String email = Merchant.normaliseEmail(command.contactEmail());
        if (merchants.existsByContactEmail(email)) {
            throw alreadyExists();
        }
        Merchant merchant = Merchant.register(command.legalName(), command.displayName(), email, command.contactPhone());
        try {
            // Flush now so a concurrent registration with the same email fails here, where it can be
            // translated, rather than at commit time as an anonymous constraint violation.
            merchants.saveAndFlush(merchant);
        } catch (DataIntegrityViolationException e) {
            throw alreadyExists();
        }
        String webhookSecret = WebhookSecrets.generate();
        configurations.save(new MerchantConfiguration(merchant.getId(), configurationService.defaultSettings(),
                webhookSecret));
        IssuedApiKey apiKey = apiKeys.issueForNewMerchant(merchant.getId());
        audit.record(merchant.getId(), AuditAction.MERCHANT_REGISTERED, Map.of("apiKeyId", apiKey.keyId()));
        snapshots.publish(merchant);
        VerificationSent verification = emailVerification.startForNewMerchant(merchant);
        log.info("Merchant registered merchantId={}", merchant.getId());
        return new RegistrationResult(merchant, apiKey, webhookSecret, verification);
    }

    /**
     * Activates a merchant, or reactivates a suspended one. A merchant that has never been active must have
     * finished onboarding (verified email, approved KYC); normally that happens through
     * {@link KycService#approve}. {@code overrideOnboarding} lets operations skip the checks (for example,
     * KYC done on paper); the override and what was skipped are written to the audit log.
     */
    @PreAuthorize("hasRole('OPS')")
    @Transactional
    public Merchant activate(UUID merchantId, String reason, boolean overrideOnboarding) {
        Merchant merchant = lookup.requireForUpdate(merchantId);
        Map<String, Object> extra = new LinkedHashMap<>();
        if (merchant.getStatus() == MerchantStatus.PENDING_ACTIVATION) {
            List<OnboardingStep> missing = merchant.missingForActivation();
            if (!missing.isEmpty() && !overrideOnboarding) {
                throw new BusinessException(MerchantErrorCode.ONBOARDING_INCOMPLETE,
                        "The merchant has not finished onboarding: " + missing + ". Approve its KYC instead, "
                                + "or set overrideOnboarding to skip the checks.",
                        Map.of("missingSteps", missing));
            }
            if (!missing.isEmpty()) {
                extra.put("onboardingOverride", true);
                extra.put("skippedSteps", missing.stream().map(Enum::name).toList());
                log.warn("Merchant activated without finishing onboarding merchantId={} skipped={}", merchantId, missing);
            }
        }
        return changeStatus(merchant, MerchantStatus.ACTIVE, reason, extra);
    }

    /** Called by {@link KycService#approve} inside its transaction, after the KYC row is approved. */
    @Transactional(propagation = Propagation.MANDATORY)
    void activateAfterKycApproval(Merchant merchant, String reason) {
        changeStatus(merchant, MerchantStatus.ACTIVE, reason, Map.of());
    }

    /**
     * Suspension blocks new tokens immediately; tokens already issued are refused by the gateway as soon
     * as it has consumed the snapshot (deny-list), and payment/refund creation is refused by their replicas.
     */
    @PreAuthorize("hasRole('OPS')")
    @Transactional
    public Merchant suspend(UUID merchantId, String reason) {
        return changeStatus(merchantId, MerchantStatus.SUSPENDED, reason);
    }

    @PreAuthorize("hasRole('OPS')")
    @Transactional
    public Merchant deactivate(UUID merchantId, String reason) {
        return changeStatus(merchantId, MerchantStatus.DEACTIVATED, reason);
    }

    @PreAuthorize("hasRole('OPS')")
    @Transactional(readOnly = true)
    public Merchant get(UUID merchantId) {
        return lookup.require(merchantId);
    }

    @PreAuthorize("hasRole('OPS')")
    @Transactional(readOnly = true)
    public Page<Merchant> list(MerchantStatus status, KycStatus kycStatus, Pageable pageable) {
        if (status != null && kycStatus != null) {
            return merchants.findByStatusAndKycStatus(status, kycStatus, pageable);
        }
        if (kycStatus != null) {
            return merchants.findByKycStatus(kycStatus, pageable);
        }
        return status == null ? merchants.findAll(pageable) : merchants.findByStatus(status, pageable);
    }

    private Merchant changeStatus(UUID merchantId, MerchantStatus target, String reason) {
        return changeStatus(lookup.require(merchantId), target, reason, Map.of());
    }

    private Merchant changeStatus(Merchant merchant, MerchantStatus target, String reason, Map<String, Object> extra) {
        UUID merchantId = merchant.getId();
        MerchantStatus from = merchant.getStatus();
        merchant.changeStatus(target, reason);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("from", from.name());
        details.put("to", target.name());
        if (reason != null) {
            details.put("reason", reason);
        }
        details.putAll(extra);
        audit.record(merchantId, AuditAction.MERCHANT_STATUS_CHANGED, details);
        snapshots.publish(merchant);
        log.info("Merchant status changed merchantId={} from={} to={}", merchantId, from, target);
        return merchant;
    }

    private static BusinessException alreadyExists() {
        return new BusinessException(MerchantErrorCode.MERCHANT_ALREADY_EXISTS,
                "A merchant is already registered with this contact email.");
    }
}
