package com.hpg.observability.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

class ObservabilityDefaultsTest {

    private MockEnvironment applyDefaults(MockEnvironment environment) {
        new ObservabilityDefaults().postProcessEnvironment(environment, new SpringApplication(ObservabilityDefaultsTest.class));
        return environment;
    }

    @Test
    void setsOpenTelemetryResourceAttributes() {
        MockEnvironment env = applyDefaults(new MockEnvironment());
        assertThat(env.getProperty("management.opentelemetry.resource-attributes[service.namespace]")).isEqualTo("hpg");
        assertThat(env.getProperty("management.opentelemetry.resource-attributes[deployment.environment.name]"))
                .isEqualTo("local");
        // Run from classes (no jar manifest), so the version falls back to "dev".
        assertThat(env.getProperty("management.opentelemetry.resource-attributes[service.version]")).isEqualTo("dev");
    }

    @Test
    void environmentComesFromHpgEnvironment() {
        MockEnvironment env = applyDefaults(new MockEnvironment().withProperty("HPG_ENVIRONMENT", "staging"));
        assertThat(env.getProperty("management.opentelemetry.resource-attributes[deployment.environment.name]"))
                .isEqualTo("staging");
    }

    @Test
    void databaseSpansNeverCarryParameterValues() {
        MockEnvironment env = applyDefaults(new MockEnvironment());
        assertThat(env.getProperty("jdbc.datasource-proxy.include-parameter-values")).isEqualTo("false");
        assertThat(env.getProperty("jdbc.includes")).isEqualTo("CONNECTION,QUERY");
    }

    @Test
    void aServicesOwnSettingWins() {
        MockEnvironment env = applyDefaults(new MockEnvironment().withProperty("jdbc.includes", "QUERY"));
        assertThat(env.getProperty("jdbc.includes")).isEqualTo("QUERY");
    }
}
