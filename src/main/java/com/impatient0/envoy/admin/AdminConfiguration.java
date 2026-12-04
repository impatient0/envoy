package com.impatient0.envoy.admin;

import jakarta.servlet.DispatcherType;
import java.time.Clock;
import java.util.EnumSet;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Spring wiring for Envoy's authenticated {@code /admin/api/**} security filter, session signer,
 * and login rate limiter (ADR 0007 §5).
 */
@Configuration
@EnableConfigurationProperties(EnvoyAdminProperties.class)
public class AdminConfiguration {

    @Bean
    public AdminSessionSigner adminSessionSigner(
            EnvoyAdminProperties properties, ObjectProvider<Clock> clockProvider) {
        return new AdminSessionSigner(properties, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    public AdminLoginRateLimiter adminLoginRateLimiter(ObjectProvider<Clock> clockProvider) {
        return new AdminLoginRateLimiter(clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    public FilterRegistrationBean<EnvoyAdminAuthFilter> envoyAdminAuthFilterRegistration(
            EnvoyAdminProperties properties, AdminSessionSigner sessionSigner) {
        FilterRegistrationBean<EnvoyAdminAuthFilter> reg =
                new FilterRegistrationBean<>(new EnvoyAdminAuthFilter(properties, sessionSigner));
        reg.setName("envoyAdminAuthFilter");
        reg.addUrlPatterns("/admin/api", "/admin/api/*");
        reg.setDispatcherTypes(EnumSet.of(DispatcherType.REQUEST));
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return reg;
    }

    @Bean
    public FilterRegistrationBean<EnvoyAdminUiFilter> envoyAdminUiFilterRegistration(
            EnvoyAdminProperties properties) {
        FilterRegistrationBean<EnvoyAdminUiFilter> reg =
                new FilterRegistrationBean<>(new EnvoyAdminUiFilter(properties));
        reg.setName("envoyAdminUiFilter");
        reg.addUrlPatterns("/admin", "/admin/*");
        reg.setDispatcherTypes(EnumSet.of(DispatcherType.REQUEST));
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 11);
        return reg;
    }
}
