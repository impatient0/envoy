package com.impatient0.envoy.admin;

import com.impatient0.envoy.admin.livemonitor.LiveContactQueryService;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.pacing.PacingAutoFitService;
import com.impatient0.envoy.pacing.PacingSessionCleaner;
import com.impatient0.envoy.pacing.PacingSufficiencyEvaluator;
import com.impatient0.envoy.pacing.PacingWorkbenchService;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.simulator.OfflinePacingSimulator;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import jakarta.servlet.DispatcherType;
import java.time.Clock;
import java.util.EnumSet;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring wiring for Envoy's authenticated {@code /admin/api/**} security filter, session signer,
 * login rate limiter, and Pacing Workbench services (ADR 0007 §5, ADR 0008 §4).
 */
@Configuration
@EnableConfigurationProperties(EnvoyAdminProperties.class)
public class AdminConfiguration {

    @Bean
    public AdminSessionSigner adminSessionSigner(EnvoyAdminProperties properties, Clock clock) {
        return new AdminSessionSigner(properties, clock);
    }

    @Bean
    public AdminLoginRateLimiter adminLoginRateLimiter(Clock clock) {
        return new AdminLoginRateLimiter(
                clock,
                AdminLoginRateLimiter.DEFAULT_MAX_FAILED_ATTEMPTS,
                AdminLoginRateLimiter.DEFAULT_WINDOW);
    }

    @Bean
    public PacingSessionCleaner pacingSessionCleaner() {
        return new PacingSessionCleaner();
    }

    @Bean
    public PacingSufficiencyEvaluator pacingSufficiencyEvaluator() {
        return new PacingSufficiencyEvaluator();
    }

    @Bean
    public PacingAutoFitService pacingAutoFitService() {
        return new PacingAutoFitService(new OfflinePacingSimulator());
    }

    @Bean
    public PacingWorkbenchService pacingWorkbenchService(
            TgCadenceReadOnlyOperations readOnlyOps,
            TgCadenceMcpProperties cadenceProperties,
            PolicyCatalogProvider catalogProvider,
            ContactSettingsService contactSettingsService,
            PacingSessionCleaner sessionCleaner,
            PacingSufficiencyEvaluator sufficiencyEvaluator,
            PacingAutoFitService autoFitService,
            RunnerProperties runnerProperties,
            Clock clock) {
        if (!(catalogProvider instanceof CompositePolicyCatalogProvider composite)) {
            throw new IllegalStateException(
                    "PacingWorkbenchService requires CompositePolicyCatalogProvider, got: "
                            + catalogProvider.getClass().getName());
        }
        return new PacingWorkbenchService(
                readOnlyOps,
                cadenceProperties,
                composite,
                contactSettingsService,
                new OfflinePacingSimulator(),
                sessionCleaner,
                sufficiencyEvaluator,
                autoFitService,
                runnerProperties,
                clock);
    }

    @Bean
    @ConditionalOnMissingBean(LiveMonitorEventBus.class)
    public LiveMonitorEventBus liveMonitorEventBus() {
        return new LiveMonitorEventBus();
    }

    @Bean
    @ConditionalOnMissingBean(ComposingHoldRegistry.class)
    public ComposingHoldRegistry composingHoldRegistry(
            EnvoyAdminProperties properties,
            Clock clock,
            LiveMonitorEventBus liveMonitorEventBus) {
        return new ComposingHoldRegistry(
                properties.composingHoldTtl(),
                clock,
                liveMonitorEventBus,
                ComposingHoldRegistry.defaultExpiryScheduler());
    }

    @Bean
    @ConditionalOnMissingBean(TakeoverBlackoutRegistry.class)
    public TakeoverBlackoutRegistry takeoverBlackoutRegistry(
            Clock clock,
            LiveMonitorEventBus liveMonitorEventBus) {
        return new TakeoverBlackoutRegistry(clock, liveMonitorEventBus);
    }

    @Bean
    @ConditionalOnMissingBean(LiveMonitorSseHub.class)
    public LiveMonitorSseHub liveMonitorSseHub(
            LiveContactQueryService liveContactQueryService,
            LiveMonitorEventBus liveMonitorEventBus,
            EnvoyAdminProperties properties,
            JsonMapper jsonMapper,
            Clock clock) {
        return new LiveMonitorSseHub(
                liveContactQueryService,
                liveMonitorEventBus,
                properties,
                jsonMapper,
                clock);
    }

    @Bean
    public FilterRegistrationBean<EnvoyAdminAuthFilter> envoyAdminAuthFilterRegistration(
            EnvoyAdminProperties properties, AdminSessionSigner sessionSigner) {
        FilterRegistrationBean<EnvoyAdminAuthFilter> reg =
                new FilterRegistrationBean<>(new EnvoyAdminAuthFilter(properties, sessionSigner));
        reg.setName("envoyAdminAuthFilter");
        reg.addUrlPatterns("/admin/api", "/admin/api/*");
        // ADR 0010 §3: Include DispatcherType.ASYNC for SseEmitter stream completion dispatches.
        reg.setDispatcherTypes(EnumSet.of(DispatcherType.REQUEST, DispatcherType.ASYNC));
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
