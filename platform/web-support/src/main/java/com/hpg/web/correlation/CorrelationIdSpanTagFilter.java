package com.hpg.web.correlation;

import com.hpg.common.correlation.CorrelationId;
import io.micrometer.common.KeyValue;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.filter.ServerHttpObservationFilter;

import java.io.IOException;

/**
 * Tags the request's span with its correlation ID ({@link CorrelationId#SPAN_TAG}), so a trace can be found from
 * the {@code X-Correlation-Id} a hospital quotes. Runs after Spring's observation filter (which creates the
 * request observation) and after {@link CorrelationIdFilter} (which resolves the ID).
 */
public class CorrelationIdSpanTagFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String correlationId = CorrelationIdFilter.current(request);
        if (correlationId != null) {
            ServerHttpObservationFilter.findObservationContext(request).ifPresent(context ->
                    context.addHighCardinalityKeyValue(KeyValue.of(CorrelationId.SPAN_TAG, correlationId)));
        }
        chain.doFilter(request, response);
    }
}
