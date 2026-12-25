package com.cityhospital.billing;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;

import java.time.Clock;

/**
 * City Hospital Billing: the hospital's own system. It raises patient bills and collects them through
 * HPG, as any outside client would: OAuth2 client credentials, the public payments/refunds API, and
 * signed webhooks. It knows nothing about HPG's internals.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class BillingApplication {

    public static void main(String[] args) {
        SpringApplication.run(BillingApplication.class, args);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
