package com.hpg.observability.methods;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.regex.Pattern;
import org.springframework.aop.ClassFilter;
import org.springframework.aop.MethodMatcher;
import org.springframework.aop.Pointcut;
import org.springframework.aop.support.StaticMethodMatcher;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;

/**
 * Which calls get a span: public methods of HPG components ({@code @Service}, {@code @RestController},
 * {@code @Repository}, {@code @Component}, exception handlers …) in {@code com.hpg.*}.
 *
 * <p>Left out, because they are noise or cannot be proxied:
 * <ul>
 *   <li>background loops: the outbox relay, scheduled jobs, recovery and housekeeping (they would start a trace
 *       every half second; the noise filters drop them anyway);</li>
 *   <li>plumbing: {@code @Configuration} classes, servlet filters, the observability module itself;</li>
 *   <li>final classes and final, static or {@code Object} methods (a proxy cannot override them).</li>
 * </ul>
 * Private methods and calls from a bean to itself ({@code this.helper()}) never pass through the proxy, so they
 * do not show up: their time is inside the caller's span.
 */
final class MethodSpanPointcut implements Pointcut {

    static final Pattern EXCLUDED = Pattern.compile(
            ".*(OutboxRelay|Jobs|Scheduler|Housekeeping|Recovery\\w*Service|Filter|Config|Properties)$");

    private static final ClassFilter CLASSES = MethodSpanPointcut::isTraced;

    private static final MethodMatcher METHODS = new StaticMethodMatcher() {
        @Override
        public boolean matches(Method method, Class<?> targetClass) {
            int modifiers = method.getModifiers();
            return Modifier.isPublic(modifiers)
                    && !Modifier.isStatic(modifiers)
                    && !Modifier.isFinal(modifiers)
                    && method.getDeclaringClass() != Object.class
                    && !method.isSynthetic()
                    && !method.isBridge();
        }
    };

    static boolean isTraced(Class<?> type) {
        String name = type.getName();
        return name.startsWith("com.hpg.")
                && !name.startsWith("com.hpg.observability.")
                && !name.contains("$$") // already a generated proxy
                && !Modifier.isFinal(type.getModifiers())
                && !type.isInterface()
                && !type.isRecord()
                && !EXCLUDED.matcher(type.getSimpleName()).matches()
                && AnnotatedElementUtils.hasAnnotation(type, Component.class)
                && !AnnotatedElementUtils.hasAnnotation(type, Configuration.class)
                && !jakartaFilter(type);
    }

    private static boolean jakartaFilter(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Class<?> i : c.getInterfaces()) {
                if (i.getName().equals("jakarta.servlet.Filter")) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public ClassFilter getClassFilter() {
        return CLASSES;
    }

    @Override
    public MethodMatcher getMethodMatcher() {
        return METHODS;
    }
}
