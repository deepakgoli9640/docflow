package com.hpg.observability.methods;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Wraps one method call in an observation named {@value MethodSpans#OBSERVATION_NAME}, shown in Jaeger as
 * {@code SimpleClassName.method}. An observation (not a raw span) so that the SQL spans and Kafka sends the
 * method makes nest under it.
 *
 * <p>Only inside an existing trace (an HTTP request or a Kafka message): a call with no current observation, or
 * under one the noise filters dropped, runs untouched, so background work never starts traces of its own.
 */
final class MethodSpanInterceptor implements MethodInterceptor {

    /** OpenTelemetry's attribute names for the class and the method (semantic conventions, "code.*"). */
    static final String CODE_NAMESPACE = "code.namespace";
    static final String CODE_FUNCTION = "code.function";
    /** Marks method spans; Spring's scheduled-task spans carry the code.* attributes too. */
    static final String KIND = "hpg.span.kind";
    static final String KIND_METHOD = "method";

    private final ObjectProvider<ObservationRegistry> registryProvider;
    private volatile ObservationRegistry registry;

    MethodSpanInterceptor(ObjectProvider<ObservationRegistry> registryProvider) {
        this.registryProvider = registryProvider;
    }

    @Override
    public Object invoke(MethodInvocation invocation) throws Throwable {
        ObservationRegistry registry = registry();
        Observation current = registry.getCurrentObservation();
        if (current == null || current.isNoop()) {
            return invocation.proceed();
        }
        Class<?> type = invocation.getThis() != null
                ? AopUtils.getTargetClass(invocation.getThis())
                : invocation.getMethod().getDeclaringClass();
        String method = invocation.getMethod().getName();
        Observation observation = Observation.createNotStarted(MethodSpans.OBSERVATION_NAME, registry)
                .contextualName(spanName(type, method))
                .highCardinalityKeyValue(CODE_NAMESPACE, type.getName())
                .highCardinalityKeyValue(CODE_FUNCTION, method)
                .highCardinalityKeyValue(KIND, KIND_METHOD)
                .start();
        try (Observation.Scope ignored = observation.openScope()) {
            return invocation.proceed();
        } catch (Throwable error) {
            observation.error(error);
            throw error;
        } finally {
            observation.stop();
        }
    }

    static String spanName(Class<?> type, String method) {
        return type.getSimpleName() + "." + method;
    }

    private ObservationRegistry registry() {
        ObservationRegistry r = registry;
        if (r == null) {
            r = registryProvider.getIfAvailable(() -> ObservationRegistry.NOOP);
            registry = r;
        }
        return r;
    }
}
