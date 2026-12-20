package com.hpg.observability.config;

import org.springframework.boot.DefaultPropertiesPropertySource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Observability settings shared by every service, as <em>default</em> properties: a service's own
 * configuration or an environment variable always wins.
 *
 * <ul>
 *   <li>Tracing on for every request (trace and span ids appear in every log line); spans are exported over
 *       OTLP to the OpenTelemetry Collector only when {@code HPG_TRACE_EXPORT=true} (the {@code obs} Compose
 *       profile). The collector batches them and forwards them to Jaeger.</li>
 *   <li>OpenTelemetry resource attributes on every span: {@code service.name} (Spring Boot sets it from
 *       {@code spring.application.name}), {@code service.namespace}, {@code service.version} (the service
 *       jar's version) and {@code deployment.environment.name} ({@code HPG_ENVIRONMENT}).</li>
 *   <li>Database spans (datasource-micrometer): one span per connection and per SQL statement, with the SQL
 *       text but never parameter values (patient data stays out of traces).</li>
 *   <li>Kafka listeners continue the trace carried in the {@code traceparent} header.</li>
 *   <li>HTTP latency histogram with SLO buckets 100/250/500/1000 ms.</li>
 *   <li>Structured JSON logs pass through the PII masking customizer.</li>
 * </ul>
 */
public class ObservabilityDefaults implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("management.tracing.sampling.probability", "${HPG_TRACE_SAMPLING:1.0}");
        defaults.put("management.otlp.tracing.endpoint", "${OTEL_EXPORTER_OTLP_TRACES_ENDPOINT:http://localhost:4318/v1/traces}");
        defaults.put("management.otlp.tracing.export.enabled", "${HPG_TRACE_EXPORT:false}");
        defaults.put("spring.kafka.listener.observation-enabled", "true");
        defaults.put("management.opentelemetry.resource-attributes[service.namespace]", "hpg");
        defaults.put("management.opentelemetry.resource-attributes[service.version]", version(application));
        defaults.put("management.opentelemetry.resource-attributes[deployment.environment.name]",
                "${HPG_ENVIRONMENT:local}");
        defaults.put("jdbc.includes", "CONNECTION,QUERY");
        defaults.put("jdbc.datasource-proxy.include-parameter-values", "false");
        defaults.put("management.metrics.distribution.percentiles-histogram.http.server.requests", "true");
        defaults.put("management.metrics.distribution.slo.http.server.requests", "100ms,250ms,500ms,1s");
        defaults.put("logging.structured.json.customizer", "com.hpg.observability.logging.PiiMaskingJsonCustomizer");
        DefaultPropertiesPropertySource.addOrMerge(defaults, environment.getPropertySources());
    }

    /**
     * The running service's version from its jar manifest; {@code dev} when run from classes (IDE, tests) or
     * when the main class is not an HPG service (a test runner's own version would be misleading).
     */
    static String version(SpringApplication application) {
        Class<?> main = application == null ? null : application.getMainApplicationClass();
        if (main == null || !main.getPackageName().startsWith("com.hpg.")) {
            return "dev";
        }
        String version = main.getPackage().getImplementationVersion();
        return version == null || version.isBlank() ? "dev" : version;
    }
}
