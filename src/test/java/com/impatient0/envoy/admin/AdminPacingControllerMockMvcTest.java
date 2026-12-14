package com.impatient0.envoy.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.mcp.PacingHistoryQuery;
import com.impatient0.envoy.mcp.PacingHistoryResponse;
import com.impatient0.envoy.mcp.PacingHistoryResponse.ChatPacingHistory;
import com.impatient0.envoy.mcp.PacingHistoryResponse.PacingMessage;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyClient;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.pacing.PacingWorkbenchService;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.testsupport.AdminTestFixtures;
import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

class AdminPacingControllerMockMvcTest {

    private static final String ADMIN_TOKEN = "test-admin-secret";
    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");

    private static PacingHistoryResponse sampleHistory(long chatId, int pairCount, int delaySec, boolean includeDaemonSession) {
        long t0 = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond();
        List<PacingMessage> msgs = new ArrayList<>();
        long msgId = 1L;
        for (int i = 0; i < pairCount; i++) {
            long ts = t0 + (i * 7_200L);
            msgs.add(new PacingMessage(msgId++, false, "peer", ts, 24, true, null, null));
            msgs.add(new PacingMessage(msgId++, true, "human", ts + delaySec, 16, false, null, null));
        }
        if (includeDaemonSession) {
            long daemonStart = t0 + (pairCount * 7_200L) + 5_000L;
            msgs.add(new PacingMessage(msgId++, false, "peer", daemonStart, 20, false, null, null));
            msgs.add(new PacingMessage(msgId++, true, "daemon", daemonStart + 15L, 25, false, null, null));
            msgs.add(new PacingMessage(msgId++, false, "peer", daemonStart + 300L, 12, false, null, null));
            msgs.add(new PacingMessage(msgId++, true, "human", daemonStart + 330L, 12, false, null, null));
        }
        return new PacingHistoryResponse(
                t0 - 60,
                null,
                false,
                List.of(new ChatPacingHistory(chatId, "Chat-" + chatId, msgs.size(), false, msgs)));
    }

    @Nested
    @WebMvcTest({
            AdminAuthController.class,
            AdminPacingController.class,
            AdminExceptionHandler.class
    })
    @Import({
            ConfiguredEndpointsTest.MockBeans.class,
            AdminTestFixtures.WebMvcSupportConfiguration.class,
            AdminConfiguration.class
    })
    @TestPropertySource(properties = {
            "envoy.admin.token=" + ADMIN_TOKEN,
            "envoy.admin.ui-enabled=false",
            "envoy.admin.cookie-secure=auto",
            "envoy.admin.session-ttl=1h"
    })
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
    class ConfiguredEndpointsTest {

        @Autowired
        private MockMvc mockMvc;

        @Autowired
        private TgCadenceReadOnlyOperations readOnlyOps;

        @Autowired
        private ContactSettingsService contactSettingsService;

        @Autowired
        private PolicyCatalogProvider policyCatalogProvider;

        @Autowired
        private PacingWorkbenchService workbenchService;

        @Autowired
        private AtomicReference<Instant> clockRef;

        @TestConfiguration
        static class MockBeans {

            @Bean
            AtomicReference<Instant> clockRef() {
                return new AtomicReference<>(NOW);
            }

            @Bean
            @Primary
            Clock testClock(AtomicReference<Instant> clockRef) {
                return new Clock() {
                    @Override
                    public java.time.ZoneId getZone() {
                        return ZoneOffset.UTC;
                    }

                    @Override
                    public Clock withZone(java.time.ZoneId zone) {
                        return this;
                    }

                    @Override
                    public Instant instant() {
                        return clockRef.get();
                    }
                };
            }

            @Bean
            TgCadenceReadOnlyOperations readOnlyOps() {
                return mock(TgCadenceReadOnlyOperations.class);
            }

            @Bean
            PolicyCatalogProvider policyCatalogProvider() {
                PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
                return AdminTestFixtures.compositePolicyCatalogProvider(
                        catalog, tools.jackson.databind.json.JsonMapper.builder().build(), Clock.fixed(NOW, ZoneOffset.UTC));
            }

            @Bean
            PolicyLoader policyLoader() {
                return new PolicyLoader();
            }

            @Bean
            ContactSettingsService contactSettingsService() {
                return mock(ContactSettingsService.class);
            }

            @Bean
            com.impatient0.envoy.admin.livemonitor.LiveContactQueryService liveContactQueryService() {
                return mock(com.impatient0.envoy.admin.livemonitor.LiveContactQueryService.class);
            }

            @Bean
            RunnerProperties runnerProperties() {
                return new RunnerProperties();
            }
        }

        @BeforeEach
        void setUp() {
            clockRef.set(NOW);
            workbenchService.clearCache();
            reset(readOnlyOps, contactSettingsService);
            when(contactSettingsService.getOrDefault(1001L)).thenReturn(
                    new ContactSettings(1001L, true, List.of("friend"), null, false, null, null, NOW, NOW));
            when(contactSettingsService.listAll()).thenReturn(List.of(
                    new ContactSettings(1001L, true, List.of("friend"), null, false, null, null, NOW, NOW)));
        }

        @Test
        void enforcesAdminAuthAndCsrfOnPacingEndpoints() throws Exception {
            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"chat\",\"scope_key\":\"1001\"}"))
                    .andExpect(status().isUnauthorized());

            MvcResult login = mockMvc.perform(post("/admin/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                    .andExpect(status().isOk())
                    .andReturn();
            Cookie sessionCookie = login.getResponse().getCookie(AdminSessionSigner.COOKIE_NAME);
            assertThat(sessionCookie).isNotNull();

            // Cookie POST without X-Envoy-Admin-Request -> 403
            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .cookie(sessionCookie)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"chat\",\"scope_key\":\"1001\"}"))
                    .andExpect(status().isForbidden());

            when(readOnlyOps.getPacingHistory(any())).thenReturn(sampleHistory(1001L, 16, 20, true));

            // Cookie + CSRF header -> 200
            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .cookie(sessionCookie)
                            .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"chat\",\"scope_key\":\"1001\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.scope_type").value("chat"))
                    .andExpect(jsonPath("$.scope_key").value("1001"))
                    .andExpect(jsonPath("$.lookback_days").value(90))
                    .andExpect(jsonPath("$.sample_summary.clean_human_sessions").value(16))
                    .andExpect(jsonPath("$.sample_summary.excluded_daemon_sessions").value(1))
                    .andExpect(jsonPath("$.sample_summary.clean_reply_pairs").value(16))
                    .andExpect(jsonPath("$.sufficiency.level").value("low_confidence"))
                    .andExpect(jsonPath("$.regime_breakdown.cold").isNumber())
                    .andExpect(jsonPath("$.ecdf.human").isArray())
                    .andExpect(jsonPath("$.ecdf.simulated").isArray());
        }

        @Test
        void cachesHistoryWithin5mTtlEvictsLruAt16AndRefreshesOnFlag() throws Exception {
            when(readOnlyOps.getPacingHistory(any())).thenAnswer(inv -> {
                PacingHistoryQuery q = inv.getArgument(0);
                long cid = (q.chatIds() != null && !q.chatIds().isEmpty()) ? q.chatIds().getFirst() : 1001L;
                return sampleHistory(cid, 18, 25, false);
            });

            // 1. Cache miss -> invokes /mcp/ro once, defaults lookback_days=90
            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"chat\",\"scope_key\":\"1001\",\"candidate_overrides\":{\"pickup_curve.min_delay\":\"5s\"}}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.current_macros.cold_min_delay_sec").value(5.0));

            // Candidate override must NOT mutate live catalog
            assertThat(policyCatalogProvider.current().chatOverrides()).isEmpty();

            // 2. Cache hit -> slider drag with different candidate_overrides does NOT call /mcp/ro again
            clockRef.set(NOW.plus(Duration.ofMinutes(2)));
            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"chat\",\"scope_key\":\"1001\",\"candidate_overrides\":{\"pickup_curve.min_delay\":\"12s\"}}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.current_macros.cold_min_delay_sec").value(12.0));

            verify(readOnlyOps, times(1)).getPacingHistory(any());

            // 3. refresh_history=true -> bypasses cache and fetches again
            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"chat\",\"scope_key\":\"1001\",\"refresh_history\":true,\"include_trace\":true,\"trace_chat_id\":1001}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.trace.contacts[0].chat_id").value(1001))
                    .andExpect(jsonPath("$.trace.scenarios[0].chats[0].chat_id").value(1001));

            verify(readOnlyOps, times(2)).getPacingHistory(any());

            // 4. Populate 18 distinct scopes -> LRU bounded at 16
            for (long chatId = 2001L; chatId <= 2018L; chatId++) {
                when(contactSettingsService.getOrDefault(chatId)).thenReturn(
                        new ContactSettings(chatId, true, List.of("friend"), null, false, null, null, NOW, NOW));
                mockMvc.perform(post("/admin/api/pacing/simulate")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"scope_type\":\"chat\",\"scope_key\":\"" + chatId + "\",\"lookback_days\":0}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.lookback_days").doesNotExist());
            }
            assertThat(workbenchService.cacheSize()).isEqualTo(PacingWorkbenchService.MAX_HISTORY_CACHE_ENTRIES);
        }

        @Test
        void globalDefaultsUsesUntaggedFallbackWhenFewerThan3ConfiguredChatsHaveCleanHistory() throws Exception {
            when(contactSettingsService.listAll()).thenReturn(List.of(
                    new ContactSettings(1001L, true, List.of("friend"), null, false, null, null, NOW, NOW)));

            when(readOnlyOps.getPacingHistory(any())).thenAnswer(inv -> {
                PacingHistoryQuery q = inv.getArgument(0);
                if (q.chatIds() != null) {
                    return sampleHistory(1001L, 10, 20, false);
                }
                // Connector-wide fallback returns 3 recent chats (2 unconfigured -> simulated under friend)
                return new PacingHistoryResponse(
                        null,
                        null,
                        false,
                        List.of(
                                sampleHistory(1001L, 25, 20, false).chats().getFirst(),
                                sampleHistory(3001L, 25, 30, false).chats().getFirst(),
                                sampleHistory(3002L, 25, 40, false).chats().getFirst()));
            });

            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"defaults\",\"scope_key\":\"global\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sample_summary.used_untagged_fallback").value(true))
                    .andExpect(jsonPath("$.sample_summary.fallback_message").isString())
                    .andExpect(jsonPath("$.sample_summary.chats_with_clean_pairs").value(3))
                    .andExpect(jsonPath("$.sufficiency.level").value("low_confidence"));

            ArgumentCaptor<PacingHistoryQuery> captor = ArgumentCaptor.forClass(PacingHistoryQuery.class);
            verify(readOnlyOps, times(2)).getPacingHistory(captor.capture());
            assertThat(captor.getAllValues().get(1).chatIds()).isNull();
            assertThat(captor.getAllValues().get(1).maxChats()).isEqualTo(25);
        }

        @Test
        void primaryProfileAndConfiguredGlobalSamplingSkipFallback() throws Exception {
            when(contactSettingsService.listAll()).thenReturn(List.of(
                    new ContactSettings(1001L, true, List.of("friend"), null, false, null, null, NOW, NOW),
                    new ContactSettings(1002L, true, List.of("friend"), null, false, null, null, NOW, NOW),
                    new ContactSettings(1003L, true, List.of("client"), null, false, null, null, NOW, NOW)));

            when(readOnlyOps.getPacingHistory(any())).thenAnswer(inv -> {
                PacingHistoryQuery q = inv.getArgument(0);
                List<ChatPacingHistory> chats = new ArrayList<>();
                if (q.chatIds() != null) {
                    for (Long cid : q.chatIds()) {
                        chats.add(sampleHistory(cid, 20, 30, false).chats().getFirst());
                    }
                }
                return new PacingHistoryResponse(null, null, false, chats);
            });

            // Primary profile 'friend' samples only [1001, 1002]
            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"primary_profile\",\"scope_key\":\"friend\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sample_summary.sampled_chats").value(2))
                    .andExpect(jsonPath("$.sample_summary.clean_reply_pairs").value(40))
                    .andExpect(jsonPath("$.sample_summary.used_untagged_fallback").value(false))
                    .andExpect(jsonPath("$.sufficiency.level").value("low_confidence"));

            // Global defaults with 3 configured non-untagged chats -> no fallback
            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"defaults\",\"scope_key\":\"global\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sample_summary.sampled_chats").value(3))
                    .andExpect(jsonPath("$.sample_summary.used_untagged_fallback").value(false));
        }

        @Test
        void autoFitReturnsPreviewWithoutHardBlockingInsufficientSamplesAndRejectsZeroPairs() throws Exception {
            // Only 5 clean pairs (< 15 threshold) -> warning-only "insufficient", still runs Auto-Fit!
            when(readOnlyOps.getPacingHistory(any())).thenReturn(sampleHistory(1001L, 5, 180, false));

            mockMvc.perform(post("/admin/api/pacing/autofit")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"chat\",\"scope_key\":\"1001\",\"pool_seeds\":3}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sufficiency.level").value("insufficient"))
                    .andExpect(jsonPath("$.sufficiency.auto_fit_recommended").value(false))
                    .andExpect(jsonPath("$.proposed_overrides['pickup_curve.min_delay']").isString())
                    .andExpect(jsonPath("$.proposed_overrides['pickup_curve.max_delay']").isString())
                    .andExpect(jsonPath("$.proposed_macros.engagement").isNumber())
                    .andExpect(jsonPath("$.baseline_loss").isNumber())
                    .andExpect(jsonPath("$.fitted_loss").isNumber())
                    .andExpect(jsonPath("$.before_metrics.ks_distance").isNumber())
                    .andExpect(jsonPath("$.after_metrics.ks_distance").isNumber())
                    .andExpect(jsonPath("$.ecdf_before.human").isArray())
                    .andExpect(jsonPath("$.ecdf_after").isArray());

            assertThat(policyCatalogProvider.current().chatOverrides()).isEmpty();

            // 0 clean pairs -> 400 BAD_REQUEST
            when(readOnlyOps.getPacingHistory(any())).thenReturn(new PacingHistoryResponse(null, null, false, List.of()));
            mockMvc.perform(post("/admin/api/pacing/autofit")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"chat\",\"scope_key\":\"1001\",\"refresh_history\":true}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").isString());

            // Unsupported modifier scope or negative lookback -> 400 BAD_REQUEST
            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"modifier\",\"scope_key\":\"concise\"}"))
                    .andExpect(status().isBadRequest());
            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"chat\",\"scope_key\":\"1001\",\"lookback_days\":-5}"))
                    .andExpect(status().isBadRequest());
        }
    }

    @Nested
    @WebMvcTest({
            AdminPacingController.class,
            AdminExceptionHandler.class
    })
    @Import({
            MissingRoTokenTest.UnconfiguredRoBeans.class,
            AdminTestFixtures.WebMvcSupportConfiguration.class,
            AdminConfiguration.class
    })
    @TestPropertySource(properties = {
            "envoy.admin.token=" + ADMIN_TOKEN,
            "envoy.admin.ui-enabled=false"
    })
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
    class MissingRoTokenTest {

        @Autowired
        private MockMvc mockMvc;

        @TestConfiguration
        static class UnconfiguredRoBeans {

            @Bean
            Clock clock() {
                return Clock.systemUTC();
            }

            @Bean
            TgCadenceMcpProperties tgCadenceMcpProperties() {
                return new TgCadenceMcpProperties("http://127.0.0.1:8765", "ctrl", "", null, null);
            }

            @Bean
            TgCadenceReadOnlyClient tgCadenceReadOnlyClient(TgCadenceMcpProperties props) {
                return TgCadenceReadOnlyClient.fromProperties(
                        props, tools.jackson.databind.json.JsonMapper.builder().build());
            }

            @Bean
            PolicyCatalogProvider policyCatalogProvider() {
                return AdminTestFixtures.compositePolicyCatalogProvider(Clock.systemUTC());
            }

            @Bean
            ContactSettingsService contactSettingsService() {
                return mock(ContactSettingsService.class);
            }

            @Bean
            com.impatient0.envoy.admin.livemonitor.LiveContactQueryService liveContactQueryService() {
                return mock(com.impatient0.envoy.admin.livemonitor.LiveContactQueryService.class);
            }
        }

        @Test
        void returns503WhenRoTokenIsUnconfigured() throws Exception {
            mockMvc.perform(post("/admin/api/pacing/simulate")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope_type\":\"defaults\",\"scope_key\":\"global\"}"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error").value(
                            "envoy.tg-cadence.ro-token (TG_CADENCE_RO_TOKEN) is not configured"));
        }
    }
}
