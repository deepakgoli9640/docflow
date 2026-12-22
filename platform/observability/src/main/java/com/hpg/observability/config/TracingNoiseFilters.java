package com.hpg.observability.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationPredicate;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Keeps traces about real work. Without these filters, the trace store fills with traces nobody reads:
 * <ul>
 *   <li><b>Database work outside a request, message or job.</b> The outbox relay polls every 500 ms on its own
 *       thread; each poll would start a new trace of two or three SQL spans, in every service. Database spans
 *       are kept only inside an existing trace (an HTTP request, a Kafka message, a scheduled job).</li>
 *   <li><b>Children of anything filtered out</b>, so a dropped request or poll leaves no stray spans behind.</li>
 *   <li><b>Actuator requests.</b> Health checks (Docker, Kubernetes probes) and Prometheus scrapes hit
 *       {@code /actuator/**} every few seconds. They are not traced, and not counted in
 *       {@code http.server.requests} either; the Grafana dashboards already exclude them.</li>
 * </ul>
 */
@AutoConfiguration
public class TracingNoiseFilters {

    static final String ACTUATOR_PREFIX = "/actuator";

    /** datasource-micrometer names its observations {@code jdbc.connection}, {@code jdbc.query}, {@code jdbc.result-set}. */
    static boolean isRootDatabaseObservation(String name, Observation.Context context) {
        return name != null && name.startsWith("jdbc.") && context.getParentObservation() == null;
    }

    /**
     * True when the enclosing observation was itself filtered out (it is a no-op but still "current"). Its children
     * must go too, or each one would surface as a stray root span: the SQL statements of a dropped relay poll, the
     * security filter spans of a dropped health check.
     */
    static boolean hasFilteredParent(Observation.Context context) {
        return context.getParentObservation() instanceof Observation parent && parent.isNoop();
    }

    static boolean isActuator(String path) {
        return path != null && (path.equals(ACTUATOR_PREFIX) || path.startsWith(ACTUATOR_PREFIX + "/"));
    }

    @Bean
    ObservationPredicate hpgDatabaseSpansOnlyInsideATrace() {
        return (name, context) -> !isRootDatabaseObservation(name, context);
    }

    @Bean
    ObservationPredicate hpgNothingUnderAFilteredObservation() {
        return (name, context) -> !hasFilteredParent(context);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass(name = "org.springframework.http.server.observation.ServerRequestObservationContext")
    static class Servlet {

        @Bean
        ObservationPredicate hpgNoActuatorObservationsServlet() {
            return (name, context) -> !(context
                    instanceof org.springframework.http.server.observation.ServerRequestObservationContext request
                    && isActuator(request.getCarrier().getRequestURI()));
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
    @ConditionalOnClass(name = "org.springframework.http.server.reactive.observation.ServerRequestObservationContext")
    static class Reactive {

        @Bean
        ObservationPredicate hpgNoActuatorObservationsReactive() {
            return (name, context) -> !(context
                    instanceof org.springframework.http.server.reactive.observation.ServerRequestObservationContext request
                    && isActuator(request.getCarrier().getPath().value()));
        }
    }
}
