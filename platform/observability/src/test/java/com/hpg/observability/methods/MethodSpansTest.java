package com.hpg.observability.methods;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.tck.TestObservationRegistry;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class MethodSpansTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MethodSpans.class))
            .withUserConfiguration(Beans.class);

    @Test
    void offByDefault_beansAreNotProxied() {
        runner.run(ctx -> {
            assertThat(ctx).doesNotHaveBean(MethodSpans.class);
            assertThat(AopUtils.isAopProxy(ctx.getBean(com.hpg.sample.OrderService.class))).isFalse();
        });
    }

    @Test
    void on_eachPublicCallInsideATraceGetsANestedSpan() {
        runner.withPropertyValues("hpg.tracing.method-spans.enabled=true").run(ctx -> {
            TestObservationRegistry registry = ctx.getBean(TestObservationRegistry.class);
            List<String> stack = ctx.getBean(Recorder.class).seen;
            com.hpg.sample.OrderService service = ctx.getBean(com.hpg.sample.OrderService.class);

            Observation.createNotStarted("http.server.requests", registry).observe(() -> service.place("A1"));

            // The repository call ran under the service's span, which ran under the request.
            assertThat(stack).containsExactly("OrderService.place", "OrderStore.save < OrderService.place");
            assertThat(registry).hasNumberOfObservationsWithNameEqualTo(MethodSpans.OBSERVATION_NAME, 2);
        });
    }

    @Test
    void on_callsOutsideATraceAreLeftAlone() {
        runner.withPropertyValues("hpg.tracing.method-spans.enabled=true").run(ctx -> {
            TestObservationRegistry registry = ctx.getBean(TestObservationRegistry.class);
            ctx.getBean(com.hpg.sample.OrderService.class).place("A1");
            assertThat(registry).doesNotHaveAnyObservation();
            assertThat(ctx.getBean(Recorder.class).seen).containsExactly("(no trace)", "(no trace)");
        });
    }

    @Test
    void on_errorsAreRecordedAndRethrown() {
        runner.withPropertyValues("hpg.tracing.method-spans.enabled=true").run(ctx -> {
            TestObservationRegistry registry = ctx.getBean(TestObservationRegistry.class);
            com.hpg.sample.OrderService service = ctx.getBean(com.hpg.sample.OrderService.class);

            assertThatThrownBy(() -> Observation.createNotStarted("http.server.requests", registry)
                    .observe(() -> service.place("boom"))).hasMessage("boom");
            assertThat(registry).hasObservationWithNameEqualTo(MethodSpans.OBSERVATION_NAME)
                    .that().hasContextualNameEqualTo("OrderService.place").assertThatError().hasMessage("boom");
        });
    }

    @Test
    void exportedMethodSpansKeepTheJavaName() {
        runner.withPropertyValues("hpg.tracing.method-spans.enabled=true").run(ctx -> {
            io.micrometer.tracing.exporter.SpanFilter filter =
                    ctx.getBean(io.micrometer.tracing.exporter.SpanFilter.class);
            io.micrometer.tracing.exporter.FinishedSpan method = org.mockito.Mockito.mock(
                    io.micrometer.tracing.exporter.FinishedSpan.class);
            org.mockito.Mockito.when(method.getTags()).thenReturn(java.util.Map.of(
                    "code.namespace", "com.hpg.refund.application.RefundService", "code.function", "create",
                    "hpg.span.kind", "method"));
            filter.map(method);
            org.mockito.Mockito.verify(method).setName("RefundService.create");

            io.micrometer.tracing.exporter.FinishedSpan other = org.mockito.Mockito.mock(
                    io.micrometer.tracing.exporter.FinishedSpan.class);
            // Spring's scheduled-task spans have code.* attributes too; they keep their own name.
            org.mockito.Mockito.when(other.getTags()).thenReturn(java.util.Map.of(
                    "code.namespace", "com.hpg.refund.infrastructure.scheduling.RefundJobs", "code.function", "recover"));
            filter.map(other);
            org.mockito.Mockito.verify(other, org.mockito.Mockito.never()).setName(org.mockito.ArgumentMatchers.any());
        });
    }

    @Test
    void pointcut_skipsBackgroundLoopsPlumbingAndNonHpgClasses() {
        assertThat(MethodSpanPointcut.isTraced(com.hpg.sample.OrderService.class)).isTrue();
        assertThat(MethodSpanPointcut.isTraced(com.hpg.sample.OrderStore.class)).isTrue();
        assertThat(MethodSpanPointcut.isTraced(com.hpg.sample.RefundJobs.class)).isFalse();
        assertThat(MethodSpanPointcut.isTraced(com.hpg.sample.OutboxRelay.class)).isFalse();
        assertThat(MethodSpanPointcut.isTraced(com.hpg.sample.FinalService.class)).isFalse();
        assertThat(MethodSpanPointcut.isTraced(Recorder.class)).isFalse(); // not in com.hpg
    }

    static class Recorder {
        final List<String> seen = new CopyOnWriteArrayList<>();
        ObservationRegistry registry;

        void record() {
            Observation current = registry.getCurrentObservation();
            if (current == null) {
                seen.add("(no trace)");
                return;
            }
            String name = current.getContextView().getContextualName();
            var parent = current.getContextView().getParentObservation();
            String parentName = parent == null ? null : parent.getContextView().getContextualName();
            seen.add(parentName != null && parentName.contains(".") ? name + " < " + parentName : name);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Beans {
        @Bean
        TestObservationRegistry registry() {
            return TestObservationRegistry.create();
        }

        @Bean
        Recorder recorder(ObservationRegistry registry) {
            Recorder r = new Recorder();
            r.registry = registry;
            return r;
        }

        @Bean
        com.hpg.sample.OrderStore orderStore(Recorder recorder) {
            return new com.hpg.sample.OrderStore(recorder::record);
        }

        @Bean
        com.hpg.sample.OrderService orderService(com.hpg.sample.OrderStore store, Recorder recorder) {
            return new com.hpg.sample.OrderService(store, recorder::record);
        }
    }
}
