package com.hpg.merchant.infrastructure.persistence;

import com.hpg.merchant.domain.MerchantKyc;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface MerchantKycRepository extends JpaRepository<MerchantKyc, UUID> {
}
