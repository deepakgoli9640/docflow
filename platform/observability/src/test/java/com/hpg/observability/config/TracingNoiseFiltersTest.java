package com.hpg.observability.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.tck.TestObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class TracingNoiseFiltersTest {

    private final TracingNoiseFilters filters = new TracingNoiseFilters();

    private TestObservationRegistry registry() {
        TestObservationRegistry registry = TestObservationRegistry.create();
        registry.observationConfig().observationPredicate(filters.hpgDatabaseSpansOnlyInsideATrace());
        registry.observationConfig().observationPredicate(filters.hpgNothingUnderAFilteredObservation());
        registry.observationConfig().observationPredicate(new TracingNoiseFilters.Servlet().hpgNoActuatorObservationsServlet());
        return registry;
    }

    @Test
    void databaseWorkOutsideATraceIsNotObserved() {
        // e.g. the outbox relay's poll on its own thread
        Observation query = Observation.createNotStarted("jdbc.query", registry());
        assertThat(query.isNoop()).isTrue();
    }

    @Test
    void queriesInsideAFilteredConnectionAreNotObservedEither() {
        // The relay's poll: its connection observation is dropped, but stays "current" while its queries run.
        ObservationRegistry registry = registry();
        Observation connection = Observation.start("jdbc.connection", registry);
        assertThat(connection.isNoop()).isTrue();
        try (Observation.Scope scope = connection.openScope()) {
            assertThat(Observation.createNotStarted("jdbc.query", registry).isNoop()).isTrue();
        }
    }

    @Test
    void securitySpansOfAFilteredHealthCheckAreNotObserved() {
        ObservationRegistry registry = registry();
        Observation health = serverRequest("/actuator/health", registry).start();
        try (Observation.Scope scope = health.openScope()) {
            assertThat(Observation.createNotStarted("spring.security.filterchains", registry).isNoop()).isTrue();
        } finally {
            health.stop();
        }
    }

    @Test
    void databaseWorkInsideATraceIsObserved() {
        ObservationRegistry registry = registry();
        Observation request = Observation.start("http.server.requests", registry);
        try (Observation.Scope scope = request.openScope()) {
            Observation query = Observation.createNotStarted("jdbc.query", registry);
            assertThat(query.isNoop()).isFalse();
            assertThat(query.getContext().getParentObservation()).isSameAs(request);
        } finally {
            request.stop();
        }
    }

    @Test
    void otherRootObservationsAreKept() {
        assertThat(Observation.createNotStarted("tasks.scheduled.execution", registry()).isNoop()).isFalse();
    }

    @Test
    void actuatorRequestsAreNotObservedButApiRequestsAre() {
        ObservationRegistry registry = registry();
        assertThat(serverRequest("/actuator/health/readiness", registry).isNoop()).isTrue();
        assertThat(serverRequest("/actuator/prometheus", registry).isNoop()).isTrue();
        assertThat(serverRequest("/api/v1/payments", registry).isNoop()).isFalse();
        assertThat(serverRequest("/actuatorish", registry).isNoop()).isFalse();
    }

    private static Observation serverRequest(String path, ObservationRegistry registry) {
        var context = new ServerRequestObservationContext(new MockHttpServletRequest("GET", path),
                new MockHttpServletResponse());
        return Observation.createNotStarted("http.server.requests", () -> context, registry);
    }
}
