package com.hpg.merchant.api;

import com.hpg.merchant.api.dto.ActivateRequest;
import com.hpg.merchant.api.dto.ConfigurationResponse;
import com.hpg.merchant.api.dto.KycResponse;
import com.hpg.merchant.api.dto.OnboardingResponse;
import com.hpg.merchant.application.KycService;
import com.hpg.merchant.domain.KycStatus;
import com.hpg.merchant.application.MerchantConfigurationService;
import com.hpg.merchant.application.MerchantSnapshotBackfill;

import com.hpg.merchant.api.dto.MerchantResponse;
import com.hpg.merchant.api.dto.StatusChangeRequest;
import com.hpg.merchant.application.MerchantOnboardingService;
import com.hpg.merchant.domain.MerchantStatus;
import com.hpg.web.paging.PageResponse;
import com.hpg.web.paging.SortValidator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/merchants")
@Tag(name = "Merchant administration (OPS)", description = "KYC review, activation, suspension and listing")
public class MerchantAdminController {

    private static final Set<String> SORTABLE = Set.of("createdAt", "updatedAt", "legalName", "status");

    private final MerchantOnboardingService onboarding;
    private final MerchantConfigurationService configurations;
    private final MerchantSnapshotBackfill snapshots;
    private final KycService kyc;

    public MerchantAdminController(MerchantOnboardingService onboarding, MerchantConfigurationService configurations,
            MerchantSnapshotBackfill snapshots, KycService kyc) {
        this.onboarding = onboarding;
        this.configurations = configurations;
        this.snapshots = snapshots;
        this.kyc = kyc;
    }

    @PostMapping("/snapshots/republish")
    @Operation(summary = "Republish every merchant's snapshot",
            description = "Rebuilds the merchant copies in payment-service, refund-service and the gateway. Safe to repeat.")
    public java.util.Map<String, Integer> republishSnapshots() {
        return java.util.Map.of("published", snapshots.republishAll());
    }

    @GetMapping
    @Operation(summary = "List merchants", description = "Sortable by: createdAt, updatedAt, legalName, status. "
            + "kycStatus=SUBMITTED&sort=updatedAt,asc is the KYC review queue, oldest first.")
    public PageResponse<MerchantResponse> list(@RequestParam(required = false) MerchantStatus status,
            @RequestParam(required = false) KycStatus kycStatus,
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        SortValidator.requireAllowed(pageable, SORTABLE);
        return PageResponse.from(onboarding.list(status, kycStatus, pageable), MerchantResponse::from);
    }

    @GetMapping("/{merchantId}")
    @Operation(summary = "Get a merchant")
    public MerchantResponse get(@PathVariable UUID merchantId) {
        return MerchantResponse.from(onboarding.get(merchantId));
    }

    @GetMapping("/{merchantId}/configuration")
    @Operation(summary = "Get a merchant's payment configuration", description = "Never includes the webhook secret.")
    public ConfigurationResponse configuration(@PathVariable UUID merchantId) {
        return ConfigurationResponse.from(configurations.getForOps(merchantId));
    }

    @GetMapping("/{merchantId}/onboarding")
    @Operation(summary = "A merchant's onboarding checklist")
    public OnboardingResponse onboarding(@PathVariable UUID merchantId) {
        return OnboardingResponse.from(kyc.progress(merchantId));
    }

    @GetMapping("/{merchantId}/kyc")
    @Operation(summary = "A merchant's KYC submission", description = "PAN and GSTIN in full, to compare with "
            + "the documents; the bank account number only as its last four digits.")
    public KycResponse kyc(@PathVariable UUID merchantId) {
        return KycResponse.forOps(kyc.getForOps(merchantId));
    }

    @PostMapping("/{merchantId}/kyc/approve")
    @Operation(summary = "Approve KYC and activate the merchant",
            description = "Needs a verified email and a passed bank account check. The reason is the reviewer's note.")
    public MerchantResponse approveKyc(@PathVariable UUID merchantId, @Valid @RequestBody StatusChangeRequest request) {
        return MerchantResponse.from(kyc.approve(merchantId, request.reason()));
    }

    @PostMapping("/{merchantId}/kyc/reject")
    @Operation(summary = "Reject KYC", description = "The reason tells the hospital what to fix; it can resubmit.")
    public MerchantResponse rejectKyc(@PathVariable UUID merchantId, @Valid @RequestBody StatusChangeRequest request) {
        return MerchantResponse.from(kyc.reject(merchantId, request.reason()));
    }

    @PostMapping("/{merchantId}/activate")
    @Operation(summary = "Activate (or reactivate a suspended) merchant",
            description = "A merchant that was never active must have finished onboarding (use kyc/approve), "
                    + "unless overrideOnboarding is true; the override is audited.")
    public MerchantResponse activate(@PathVariable UUID merchantId, @Valid @RequestBody ActivateRequest request) {
        return MerchantResponse.from(onboarding.activate(merchantId, request.reason(), request.overrideOnboarding()));
    }

    @PostMapping("/{merchantId}/suspend")
    @Operation(summary = "Suspend a merchant", description = "New tokens are refused immediately.")
    public MerchantResponse suspend(@PathVariable UUID merchantId, @Valid @RequestBody StatusChangeRequest request) {
        return MerchantResponse.from(onboarding.suspend(merchantId, request.reason()));
    }

    @PostMapping("/{merchantId}/deactivate")
    @Operation(summary = "Permanently deactivate a merchant")
    public MerchantResponse deactivate(@PathVariable UUID merchantId, @Valid @RequestBody StatusChangeRequest request) {
        return MerchantResponse.from(onboarding.deactivate(merchantId, request.reason()));
    }
}
