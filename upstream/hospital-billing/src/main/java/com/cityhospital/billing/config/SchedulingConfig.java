package com.cityhospital.billing.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Background jobs (dispatcher, poller, nightly reconciliation). Tests switch them off and drive them directly. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "billing.scheduling-enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
