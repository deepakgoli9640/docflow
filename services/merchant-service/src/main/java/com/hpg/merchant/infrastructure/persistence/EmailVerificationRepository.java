package com.hpg.merchant.infrastructure.persistence;

import com.hpg.merchant.domain.EmailVerification;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface EmailVerificationRepository extends JpaRepository<EmailVerification, UUID> {
}
