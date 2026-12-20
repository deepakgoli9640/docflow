package com.hpg.gateway.filter;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.handler.TracingObservationHandler;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CorrelationIdWebFilterTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private final WebFilterChain chain = exchange -> Mono.empty();

    /** What WebFlux and the tracing handler set up before any WebFilter runs. */
    private static MockServerWebExchange exchangeWithObservation(String correlationHeader, Span span) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.post("/api/v1/payments");
        if (correlationHeader != null) {
            request.header("X-Correlation-Id", correlationHeader);
        }
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        ServerRequestObservationContext context = new ServerRequestObservationContext(exchange.getRequest(),
                exchange.getResponse(), exchange.getAttributes());
        if (span != null) {
            TracingObservationHandler.TracingContext tracing = new TracingObservationHandler.TracingContext();
            tracing.setSpan(span);
            context.put(TracingObservationHandler.TracingContext.class, tracing);
        }
        exchange.getAttributes().put(ServerRequestObservationContext.CURRENT_OBSERVATION_CONTEXT_ATTRIBUTE, context);
        return exchange;
    }

    private static Span span(String traceId) {
        Span span = mock(Span.class);
        TraceContext traceContext = mock(TraceContext.class);
        when(traceContext.traceId()).thenReturn(traceId);
        when(span.context()).thenReturn(traceContext);
        return span;
    }

    private static ServerRequestObservationContext context(MockServerWebExchange exchange) {
        return ServerRequestObservationContext.findCurrent(exchange.getAttributes()).orElseThrow();
    }

    @Test
    void returnsTheTraceIdAndTagsTheSpanWithTheCorrelationId() {
        MockServerWebExchange exchange = exchangeWithObservation("my-test-1", span(TRACE_ID));
        new CorrelationIdWebFilter().filter(exchange, chain).block();

        assertThat(exchange.getResponse().getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        assertThat(exchange.getResponse().getHeaders().getFirst("X-Correlation-Id")).isEqualTo("my-test-1");
        assertThat(context(exchange).getHighCardinalityKeyValue("correlation.id").getValue()).isEqualTo("my-test-1");
        assertThat(context(exchange).getLowCardinalityKeyValue("correlation.id")).isNull();   // never a metric label
    }

    @Test
    void noTraceIdHeaderWhenTracingIsOff() {
        MockServerWebExchange exchange = exchangeWithObservation("my-test-2", null);
        new CorrelationIdWebFilter().filter(exchange, chain).block();

        assertThat(exchange.getResponse().getHeaders().containsKey("X-Trace-Id")).isFalse();
        assertThat(context(exchange).getHighCardinalityKeyValue("correlation.id").getValue()).isEqualTo("my-test-2");
    }

    @Test
    void stillWorksWithoutAnyObservation() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/payments"));
        new CorrelationIdWebFilter().filter(exchange, chain).block();

        assertThat(exchange.getResponse().getHeaders().getFirst("X-Correlation-Id")).isNotBlank();
        assertThat(exchange.getResponse().getHeaders().containsKey("X-Trace-Id")).isFalse();
    }
}
