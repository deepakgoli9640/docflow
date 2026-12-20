package com.hpg.gateway.filter;

import com.hpg.common.correlation.CorrelationId;
import io.micrometer.common.KeyValue;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.handler.TracingObservationHandler;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Accepts a safe client-supplied {@code X-Correlation-Id} or generates one, forwards it to the
 * downstream service and returns it to the client. Runs before security so that even 401 responses
 * carry it.
 *
 * <p>It also makes the request easy to find in the tracing UI: the span is tagged with the correlation ID
 * ({@code correlation.id}), and the response carries the trace ID in {@code X-Trace-Id}, ready to paste into
 * Jaeger's "Lookup by Trace ID". The gateway is the only place that sets {@code X-Trace-Id}: every client request
 * enters here, and the services continue the same trace.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdWebFilter implements WebFilter {

    public static final String ATTRIBUTE = CorrelationIdWebFilter.class.getName() + ".id";
    /** The request's trace ID (32 hex characters), for "Lookup by Trace ID" in Jaeger. */
    public static final String TRACE_ID_HEADER = "X-Trace-Id";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String correlationId = CorrelationId.resolve(exchange.getRequest().getHeaders().getFirst(CorrelationId.HEADER));
        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(h -> h.set(CorrelationId.HEADER, correlationId))
                .build();
        ServerWebExchange mutated = exchange.mutate().request(request).build();
        mutated.getAttributes().put(ATTRIBUTE, correlationId);
        mutated.getResponse().getHeaders().set(CorrelationId.HEADER, correlationId);
        // WebFlux starts the request observation before any WebFilter, so its context is already here.
        ServerRequestObservationContext.findCurrent(mutated.getAttributes()).ifPresent(context -> {
            context.addHighCardinalityKeyValue(KeyValue.of(CorrelationId.SPAN_TAG, correlationId));
            String traceId = traceId(context);
            if (traceId != null) {
                mutated.getResponse().getHeaders().set(TRACE_ID_HEADER, traceId);
            }
        });
        return chain.filter(mutated);
    }

    /** The trace ID of the span the tracing handler opened for this request; null when tracing is off. */
    static String traceId(ServerRequestObservationContext context) {
        TracingObservationHandler.TracingContext tracing = context.get(TracingObservationHandler.TracingContext.class);
        Span span = tracing == null ? null : tracing.getSpan();
        return span == null || span.isNoop() ? null : span.context().traceId();
    }

    public static String of(ServerWebExchange exchange) {
        Object value = exchange.getAttribute(ATTRIBUTE);
        return value != null ? value.toString() : null;
    }
}
