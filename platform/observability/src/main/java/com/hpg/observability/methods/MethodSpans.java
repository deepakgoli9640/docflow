package com.hpg.observability.methods;

import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.exporter.SpanFilter;
import org.springframework.aop.Advisor;
import org.springframework.aop.config.AopConfigUtils;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.ImportBeanDefinitionRegistrar;
import org.springframework.context.annotation.Role;
import org.springframework.core.type.AnnotationMetadata;

/**
 * Inspect mode only: one span per call to a public method of an HPG bean, so a trace in Jaeger reads as the
 * call tree of a click ({@code RefundController.create} → {@code RefundService.create} →
 * {@code IdempotencyStore.reserve} → its SQL …). Off unless {@code hpg.tracing.method-spans.enabled=true};
 * {@code scripts/record-click.sh up} turns it on (docs/inspect-a-click.md).
 *
 * <p>Uses plain Spring AOP (no AspectJ weaver): proxies only the beans {@link MethodSpanPointcut} picks, and
 * only when the switch is on, so normal runs are byte-for-byte unchanged. Servlet services only; the gateway
 * is reactive and already has one span per route.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "hpg.tracing.method-spans.enabled", havingValue = "true")
@Import(MethodSpans.ProxyCreatorRegistrar.class)
public class MethodSpans {

    /** Observation name of every method span; its timer is denied below, so no metrics are added. */
    public static final String OBSERVATION_NAME = "hpg.method";

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static Advisor hpgMethodSpanAdvisor(ObjectProvider<ObservationRegistry> registry) {
        DefaultPointcutAdvisor advisor = new DefaultPointcutAdvisor(new MethodSpanPointcut(),
                new MethodSpanInterceptor(registry));
        // Run inside @Transactional, so a method's span holds the SQL it issues.
        advisor.setOrder(Integer.MAX_VALUE - 10);
        return advisor;
    }

    @Bean
    MeterFilter hpgNoMetricsForMethodSpans() {
        return MeterFilter.deny(id -> id.getName().startsWith(OBSERVATION_NAME));
    }

    /**
     * Micrometer writes span names in lower-hyphen case ({@code refund-service.create}), which in Jaeger reads like
     * the service name. Method spans get their Java spelling back ({@code RefundService.create}) on export.
     */
    @Bean
    SpanFilter hpgJavaNamesForMethodSpans() {
        return span -> {
            if (!MethodSpanInterceptor.KIND_METHOD.equals(span.getTags().get(MethodSpanInterceptor.KIND))) {
                return span;
            }
            String type = span.getTags().get(MethodSpanInterceptor.CODE_NAMESPACE);
            String method = span.getTags().get(MethodSpanInterceptor.CODE_FUNCTION);
            return type == null || method == null ? span
                    : span.setName(type.substring(type.lastIndexOf('.') + 1) + "." + method);
        };
    }

    /**
     * Makes sure an auto-proxy creator exists (services with {@code @Transactional} already have one; this does
     * nothing then), using class-based proxies so beans injected by their concrete class keep working.
     */
    static class ProxyCreatorRegistrar implements ImportBeanDefinitionRegistrar {
        @Override
        public void registerBeanDefinitions(AnnotationMetadata metadata, BeanDefinitionRegistry registry) {
            AopConfigUtils.registerAutoProxyCreatorIfNecessary(registry);
            AopConfigUtils.forceAutoProxyCreatorToUseClassProxying(registry);
        }
    }
}
