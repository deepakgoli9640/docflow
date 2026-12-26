package com.cityhospital.billing.his;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Past;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

/** Front-office registration form. */
public record NewPatient(
        @NotBlank @Size(max = 100) String name,
        @NotBlank @Pattern(regexp = "MALE|FEMALE|OTHER") String gender,
        @Past LocalDate dateOfBirth,
        @NotBlank @Pattern(regexp = "\\+?[0-9]{10,15}", message = "10-15 digits, optionally starting with +") String phone,
        @Email @Size(max = 254) String email,
        @Size(max = 255) String address) {
}
