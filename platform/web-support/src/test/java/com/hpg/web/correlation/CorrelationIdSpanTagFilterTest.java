package com.hpg.web.correlation;

import io.micrometer.observation.tck.TestObservationRegistry;
import io.micrometer.observation.tck.TestObservationRegistryAssert;
import jakarta.servlet.http.HttpServlet;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.ServerHttpObservationFilter;

import static org.assertj.core.api.Assertions.assertThat;

class CorrelationIdSpanTagFilterTest {

    /** Same order as in a service: observation filter, then correlation ID, then the span tag. */
    private MockHttpServletResponse call(TestObservationRegistry registry, String correlationHeader) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/payments");
        if (correlationHeader != null) {
            request.addHeader("X-Correlation-Id", correlationHeader);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        new MockFilterChain(new HttpServlet() { }, new ServerHttpObservationFilter(registry),
                new CorrelationIdFilter(), new CorrelationIdSpanTagFilter()).doFilter(request, response);
        return response;
    }

    @Test
    void tagsTheRequestSpanWithTheClientsCorrelationId() throws Exception {
        TestObservationRegistry registry = TestObservationRegistry.create();
        call(registry, "my-test-1");
        TestObservationRegistryAssert.assertThat(registry)
                .hasObservationWithNameEqualTo("http.server.requests").that()
                .hasHighCardinalityKeyValue("correlation.id", "my-test-1")
                .doesNotHaveLowCardinalityKeyValueWithKey("correlation.id");   // never a metric label
    }

    @Test
    void tagsAGeneratedIdWhenTheClientSentNoneOrAnUnsafeOne() throws Exception {
        TestObservationRegistry registry = TestObservationRegistry.create();
        MockHttpServletResponse response = call(registry, "bad value\nwith newline");
        String generated = response.getHeader("X-Correlation-Id");
        assertThat(generated).isNotBlank().doesNotContain("value").doesNotContain("\n");   // not "bad": a random UUID can contain it
        TestObservationRegistryAssert.assertThat(registry)
                .hasObservationWithNameEqualTo("http.server.requests").that()
                .hasHighCardinalityKeyValue("correlation.id", generated);
    }
}
