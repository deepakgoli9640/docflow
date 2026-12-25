package com.hpg.merchant.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record VerifyEmailRequest(@NotBlank @Pattern(regexp = "[0-9]{6}", message = "must be 6 digits") String code) {

    @Override
    public String toString() {
        return "VerifyEmailRequest[code=******]";
    }
}
