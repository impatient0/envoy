package com.impatient0.envoy.testsupport;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.impatient0.envoy.admin.AdminLoginRateLimiter;
import com.impatient0.envoy.admin.EnvoyAdminProperties;
import com.impatient0.envoy.admin.EnvoyAdminProperties.CookieSecureMode;
import com.impatient0.envoy.admin.livemonitor.LiveContactControlService;
import com.impatient0.envoy.admin.livemonitor.LiveContactQueryService;
import com.impatient0.envoy.honcho.HonchoPeerIdResolver;
import com.impatient0.envoy.llm.ModelCatalogService;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mission.ContactControlService;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService;
import com.impatient0.envoy.runner.StyleProfileCuratorService;
import com.impatient0.envoy.state.AdminContactFavoriteRepository;
import com.impatient0.envoy.state.ChatPragmaticsProfileRepository;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.StyleLibraryRepository;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Fallback;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only builders, defaults, and {@code @WebMvcTest} collaborator configuration for
 * {@code com.impatient0.envoy.admin} and {@code com.impatient0.envoy.pacing}, keeping test
 * convenience out of {@code src/main} constructors.
 */
public final class AdminTestFixtures {

    private static final Path DEFAULT_POLICIES_PATH = Path.of("config/policies.yaml");

    private AdminTestFixtures() {}

    public static EnvoyAdminProperties adminProperties(String token) {
        return new EnvoyAdminProperties(
                token,
                true,
                CookieSecureMode.AUTO,
                EnvoyAdminProperties.DEFAULT_SESSION_TTL,
                EnvoyAdminProperties.DEFAULT_LIVE_STREAM_HEARTBEAT_INTERVAL,
                EnvoyAdminProperties.DEFAULT_COMPOSING_HOLD_TTL);
    }

    public static EnvoyAdminProperties adminProperties(
            String token,
            boolean uiEnabled,
            CookieSecureMode cookieSecure,
            Duration sessionTtl) {
        return new EnvoyAdminProperties(
                token,
                uiEnabled,
                cookieSecure,
                sessionTtl,
                EnvoyAdminProperties.DEFAULT_LIVE_STREAM_HEARTBEAT_INTERVAL,
                EnvoyAdminProperties.DEFAULT_COMPOSING_HOLD_TTL);
    }

    public static EnvoyAdminProperties adminProperties(
            String token,
            boolean uiEnabled,
            CookieSecureMode cookieSecure,
            Duration sessionTtl,
            Duration liveStreamHeartbeatInterval) {
        return new EnvoyAdminProperties(
                token,
                uiEnabled,
                cookieSecure,
                sessionTtl,
                liveStreamHeartbeatInterval,
                EnvoyAdminProperties.DEFAULT_COMPOSING_HOLD_TTL);
    }

    public static AdminLoginRateLimiter loginRateLimiter(Clock clock) {
        return new AdminLoginRateLimiter(
                clock,
                AdminLoginRateLimiter.DEFAULT_MAX_FAILED_ATTEMPTS,
                AdminLoginRateLimiter.DEFAULT_WINDOW);
    }

    public static TgCadenceMcpProperties tgCadenceMcpProperties(String controlToken, String roToken) {
        return new TgCadenceMcpProperties(
                "http://127.0.0.1:8765",
                controlToken,
                roToken,
                Duration.ofSeconds(5),
                Duration.ofSeconds(15));
    }

    public static CompositePolicyCatalogProvider compositePolicyCatalogProvider(Clock clock) {
        PolicyCatalog baseline = new PolicyLoader().load(DEFAULT_POLICIES_PATH);
        return compositePolicyCatalogProvider(baseline, JsonMapper.builder().build(), clock);
    }

    public static CompositePolicyCatalogProvider compositePolicyCatalogProvider(
            PolicyCatalog baseline, JsonMapper jsonMapper, Clock clock) {
        PolicyOverrideRepository overrideRepo = mock(PolicyOverrideRepository.class);
        when(overrideRepo.findAll()).thenReturn(List.of());
        StyleLibraryRepository styleLibraryRepo = mock(StyleLibraryRepository.class);
        when(styleLibraryRepo.findAllSlugs()).thenReturn(List.of());
        return new CompositePolicyCatalogProvider(
                PolicyCatalogProvider.staticCatalog(baseline),
                overrideRepo,
                styleLibraryRepo,
                new PolicyLoader(),
                jsonMapper,
                clock);
    }

    /**
     * Supplies default mocks and value beans for {@code @WebMvcTest} slices importing
     * {@link com.impatient0.envoy.admin.AdminConfiguration} so individual test suites only declare
     * the collaborators they directly stub or assert against.
     */
    @TestConfiguration(proxyBeanMethods = false)
    public static class WebMvcSupportConfiguration {

        @Bean
        @Fallback
        public Clock fallbackAdminTestClock() {
            return Clock.systemUTC();
        }

        @Bean
        @Fallback
        public RunnerProperties fallbackRunnerProperties() {
            return new RunnerProperties();
        }

        @Bean
        @Fallback
        public TgCadenceMcpProperties fallbackTgCadenceMcpProperties() {
            return AdminTestFixtures.tgCadenceMcpProperties("test-control-token", "test-ro-token");
        }

        @Bean
        @Fallback
        public TgCadenceReadOnlyOperations fallbackTgCadenceReadOnlyOperations() {
            return mock(TgCadenceReadOnlyOperations.class);
        }

        @Bean
        @Fallback
        public PolicyCatalogProvider fallbackPolicyCatalogProvider(Clock clock) {
            return AdminTestFixtures.compositePolicyCatalogProvider(clock);
        }

        @Bean
        @Fallback
        public PolicyResolver fallbackPolicyResolver(PolicyCatalogProvider policyCatalogProvider) {
            return new PolicyResolver(policyCatalogProvider);
        }

        @Bean
        @Fallback
        public ContactSettingsService fallbackContactSettingsService() {
            return mock(ContactSettingsService.class);
        }

        @Bean
        @Fallback
        public ContactControlService fallbackContactControlService() {
            return mock(ContactControlService.class);
        }

        @Bean
        @Fallback
        public PolicyOverrideService fallbackPolicyOverrideService() {
            return mock(PolicyOverrideService.class);
        }

        @Bean
        @Fallback
        public HonchoPeerIdResolver fallbackHonchoPeerIdResolver() {
            return new HonchoPeerIdResolver();
        }

        @Bean
        @Fallback
        public LastPromptSnapshotStore fallbackLastPromptSnapshotStore() {
            return RunnerFixtures.lastPromptSnapshotStore();
        }

        @Bean
        @Fallback
        public AdminContactFavoriteRepository fallbackAdminContactFavoriteRepository() {
            return mock(AdminContactFavoriteRepository.class);
        }

        @Bean
        @Fallback
        public LiveContactQueryService fallbackLiveContactQueryService() {
            return mock(LiveContactQueryService.class);
        }

        @Bean
        @Fallback
        public LiveContactControlService fallbackLiveContactControlService() {
            return mock(LiveContactControlService.class);
        }

        @Bean
        @Fallback
        public ChatStyleProfileRepository fallbackChatStyleProfileRepository() {
            return mock(ChatStyleProfileRepository.class);
        }

        @Bean
        @Fallback
        public StyleProfileCuratorService fallbackStyleProfileCuratorService() {
            return mock(StyleProfileCuratorService.class);
        }

        @Bean
        @Fallback
        public ChatPragmaticsProfileRepository fallbackChatPragmaticsProfileRepository() {
            return mock(ChatPragmaticsProfileRepository.class);
        }

        @Bean
        @Fallback
        public StickerEmojiPragmaticsService fallbackStickerEmojiPragmaticsService() {
            return mock(StickerEmojiPragmaticsService.class);
        }

        @Bean
        @Fallback
        public ModelCatalogService fallbackModelCatalogService() {
            return mock(ModelCatalogService.class);
        }
    }
}
