package com.cityhospital.billing.bill;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

public record NewBill(
        @NotBlank @Size(max = 100) String patientName,
        @Email @Size(max = 254) String patientEmail,
        @Pattern(regexp = "^$|\\+?[0-9]{10,15}", message = "10-15 digits, optionally starting with +") String patientPhone,
        @NotBlank @Size(max = 255) String description,
        @NotNull @DecimalMin("1.00") @DecimalMax("10000000.00") @Digits(integer = 8, fraction = 2) BigDecimal amount) {
}
