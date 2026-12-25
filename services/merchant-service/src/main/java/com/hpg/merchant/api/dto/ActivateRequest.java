package com.hpg.merchant.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * @param overrideOnboarding activate a never-active merchant even though email verification or KYC approval
 *                           is missing (for example KYC done on paper). Audited. Normally approve KYC instead.
 */
public record ActivateRequest(@NotBlank @Size(max = 500) String reason, boolean overrideOnboarding) {
}
