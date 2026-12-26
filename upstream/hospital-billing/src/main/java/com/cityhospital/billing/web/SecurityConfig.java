package com.cityhospital.billing.web;

import com.cityhospital.billing.config.BillingProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

import java.util.List;
import java.util.Map;

/**
 * The billing desk needs a login; the webhook endpoint and the patient's return page do not.
 * The webhook is authenticated by its HMAC signature instead, so it is excluded from CSRF too.
 */
@Configuration
public class SecurityConfig {

    /** JSON API for scripts and tests: HTTP Basic, no session, no CSRF (no browser involved). */
    @Bean
    @Order(1)
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        return http.securityMatcher("/api/**")
                .authorizeHttpRequests(a -> a.anyRequest().authenticated())
                .httpBasic(Customizer.withDefaults())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(c -> c.disable())
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain desk(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/hpg/webhooks", "/payments/return", "/css/**", "/actuator/health", "/login",
                                "/error").permitAll()
                        // Who may do what. ADMIN (the configured desk account) may do everything.
                        .requestMatchers(HttpMethod.POST, "/encounters/*/coverage", "/encounters/*/preauth",
                                "/encounters/*/preauth/**").hasAnyRole("INSURANCE", "ADMIN")
                        .requestMatchers(HttpMethod.POST, "/claims/**").hasAnyRole("FINANCE", "ADMIN")
                        .requestMatchers("/claims").hasAnyRole("INSURANCE", "FINANCE", "MANAGER", "ADMIN")
                        .requestMatchers(HttpMethod.POST, "/discounts/**", "/encounters/*/refund-online",
                                "/encounters/*/refund-counter").hasAnyRole("MANAGER", "ADMIN")
                        .requestMatchers("/approvals").hasAnyRole("MANAGER", "ADMIN")
                        .requestMatchers(HttpMethod.POST, "/shifts/*/verify").hasAnyRole("MANAGER", "FINANCE", "ADMIN")
                        .requestMatchers("/reports/**").hasAnyRole("MANAGER", "FINANCE", "ADMIN")
                        .requestMatchers("/settings", "/settings/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .formLogin(f -> f.loginPage("/login").defaultSuccessUrl("/bills", true).permitAll())
                .logout(l -> l.logoutSuccessUrl("/login?logout"))
                .csrf(c -> c.ignoringRequestMatchers("/hpg/webhooks"))
                .build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * Staff accounts. The configured desk account is the administrator. The demo staff below share its password
     * and each has only the role of its desk, so that maker-checker can be shown: a billing executive requests
     * a discount, a manager approves it, finance settles claims.
     */
    public static final Map<String, List<String>> STAFF = Map.of(
            "billing", List.of("BILLING"),
            "insurance", List.of("INSURANCE"),
            "manager", List.of("MANAGER", "BILLING"),
            "finance", List.of("FINANCE"));

    @Bean
    UserDetailsService users(BillingProperties properties, PasswordEncoder encoder) {
        String password = encoder.encode(properties.desk().password());
        InMemoryUserDetailsManager users = new InMemoryUserDetailsManager(User.withUsername(properties.desk().username())
                .password(password).roles("ADMIN").build());
        STAFF.forEach((name, roles) -> {
            if (!name.equals(properties.desk().username())) {
                users.createUser(User.withUsername(name).password(password).roles(roles.toArray(String[]::new)).build());
            }
        });
        return users;
    }
}
