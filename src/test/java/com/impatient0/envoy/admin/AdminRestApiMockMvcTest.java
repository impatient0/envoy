package com.impatient0.envoy.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.admin.livemonitor.LiveContactControlService;
import com.impatient0.envoy.admin.livemonitor.LiveContactQueryService;
import com.impatient0.envoy.admin.livemonitor.dto.ClearTakeoverBlackoutResult;
import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmParameterSchema;
import com.impatient0.envoy.llm.LlmToolDefinition;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.mission.ContactControlService;
import com.impatient0.envoy.mission.EnvoyStatusService;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.PolicyValidationException;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.testsupport.AdminTestFixtures;
import com.impatient0.envoy.testsupport.MissionFixtures;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import java.nio.file.Path;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

@WebMvcTest({
        AdminAuthController.class,
        AdminStatusController.class,
        AdminContactsController.class,
        AdminPoliciesController.class,
        AdminExceptionHandler.class
})
@Import({
        AdminRestApiMockMvcTest.MockServicesConfig.class,
        AdminTestFixtures.WebMvcSupportConfiguration.class,
        AdminConfiguration.class
})
@TestPropertySource(properties = {
        "envoy.admin.token=test-admin-secret",
        "envoy.admin.ui-enabled=false",
        "envoy.admin.cookie-secure=auto",
        "envoy.admin.session-ttl=1h"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AdminRestApiMockMvcTest {

    private static final Instant START = Instant.parse("2026-12-03T12:00:00Z");
    private static final String ADMIN_TOKEN = "test-admin-secret";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AtomicReference<Instant> clockNow;

    @Autowired
    private EnvoyStatusService envoyStatusService;

    @Autowired
    private ContactControlService contactControlService;

    @Autowired
    private ContactSettingsService contactSettingsService;

    @Autowired
    private PolicyOverrideService policyOverrideService;

    @Autowired
    private PolicyCatalogProvider policyCatalogProvider;

    @Autowired
    private LastPromptSnapshotStore lastPromptSnapshotStore;

    @Autowired
    private LiveContactControlService liveContactControlService;

    @TestConfiguration
    static class MockServicesConfig {

        @Bean
        AtomicReference<Instant> clockNow() {
            return new AtomicReference<>(START);
        }

        @Bean
        @Primary
        Clock testClock(AtomicReference<Instant> clockNow) {
            return new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return clockNow.get();
                }
            };
        }

        @Bean
        EnvoyStatusService envoyStatusService() {
            return mock(EnvoyStatusService.class);
        }

        @Bean
        ContactControlService contactControlService() {
            return mock(ContactControlService.class);
        }

        @Bean
        ContactSettingsService contactSettingsService() {
            return mock(ContactSettingsService.class);
        }

        @Bean
        PolicyOverrideService policyOverrideService() {
            return mock(PolicyOverrideService.class);
        }

        @Bean
        PolicyCatalogProvider policyCatalogProvider() {
            return mock(CompositePolicyCatalogProvider.class);
        }

        @Bean
        LastPromptSnapshotStore lastPromptSnapshotStore() {
            return RunnerFixtures.lastPromptSnapshotStore();
        }

        @Bean
        LiveContactQueryService liveContactQueryService() {
            return mock(LiveContactQueryService.class);
        }

        @Bean
        LiveContactControlService liveContactControlService() {
            return mock(LiveContactControlService.class);
        }
    }

    @BeforeEach
    void resetClock() {
        clockNow.set(START);
    }

    @Test
    void enforcesAuthCookieRateLimitCsrfHeadersAndLogoutRevocation() throws Exception {
        // Unauthenticated GET /session returns 200 without 401 challenge
        mockMvc.perform(get("/admin/api/auth/session"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.authenticated").value(false))
                .andExpect(jsonPath("$.auth_method").value(nullValue()))
                .andExpect(jsonPath("$.expires_at").value(nullValue()));

        // Protected route without credentials -> 401 + security headers
        mockMvc.perform(get("/admin/api/status"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("Cache-Control", "no-store"));

        // No permissive CORS
        mockMvc.perform(options("/admin/api/status")
                        .header("Origin", "https://evil.example")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

        // 5 failed logins from same IP -> 401, 6th -> 429
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/admin/api/auth/login")
                            .with(req -> {
                                req.setRemoteAddr("192.0.2.10");
                                return req;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"token\":\"wrong-token\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string("Cache-Control", "no-store"));
        }

        mockMvc.perform(post("/admin/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("192.0.2.10");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error").exists());

        // Different IP succeeds and sets HttpOnly; SameSite=Strict; Path=/admin/api; Secure when X-Forwarded-Proto: https
        MvcResult loginResult = mockMvc.perform(post("/admin/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("192.0.2.20");
                            return req;
                        })
                        .header("X-Forwarded-Proto", "https")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.auth_method").value("cookie"))
                .andExpect(jsonPath("$.expires_at").value("2026-12-03T13:00:00Z"))
                .andReturn();

        String setCookie = loginResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie)
                .isNotNull()
                .contains("envoy_admin_session=")
                .contains("HttpOnly")
                .contains("SameSite=Strict")
                .contains("Path=/admin/api")
                .contains("Max-Age=3600")
                .contains("Secure");

        String cookieVal = extractCookieValue(setCookie);
        Cookie sessionCookie = new Cookie(AdminSessionSigner.COOKIE_NAME, cookieVal);

        // Plain HTTP auto mode omits Secure
        MvcResult plainLogin = mockMvc.perform(post("/admin/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("192.0.2.21");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(plainLogin.getResponse().getHeader(HttpHeaders.SET_COOKIE)).doesNotContain("Secure");

        // Session check via cookie returns authenticated=true, auth_method=cookie
        mockMvc.perform(get("/admin/api/auth/session").cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.auth_method").value("cookie"))
                .andExpect(jsonPath("$.expires_at").value("2026-12-03T13:00:00Z"));

        // Mutating request via cookie WITHOUT X-Envoy-Admin-Request: 1 -> 403 Forbidden
        mockMvc.perform(post("/admin/api/contacts/1001/resume").cookie(sessionCookie))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Missing or invalid X-Envoy-Admin-Request header"));

        // Mutating request via cookie WITH X-Envoy-Admin-Request: 1 -> allowed
        ContactControlService.ContactSummary resumedSummary = sampleContactSummary(1001L, false);
        when(contactControlService.resumeChat(1001L, true)).thenReturn(resumedSummary);
        mockMvc.perform(post("/admin/api/contacts/1001/resume")
                        .cookie(sessionCookie)
                        .header("X-Envoy-Admin-Request", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(1001));

        // Logout requires CSRF header with cookie, revokes session ID, and sets Max-Age=0
        mockMvc.perform(post("/admin/api/auth/logout").cookie(sessionCookie))
                .andExpect(status().isForbidden());

        MvcResult logoutResult = mockMvc.perform(post("/admin/api/auth/logout")
                        .cookie(sessionCookie)
                        .header("X-Envoy-Admin-Request", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false))
                .andExpect(jsonPath("$.auth_method").value(nullValue()))
                .andReturn();
        String clearedCookie = logoutResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(clearedCookie).contains("Max-Age=0");

        // Revoked cookie is now rejected
        mockMvc.perform(get("/admin/api/status").cookie(sessionCookie))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/admin/api/auth/session").cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false));

        // Advance clock > 60s -> previously rate-limited IP can log in again
        clockNow.set(START.plusSeconds(61));
        mockMvc.perform(post("/admin/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("192.0.2.10");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void bearerAuthSupportsMutatingRoutesStatusContactsAndPoliciesEndpoints() throws Exception {
        // Bearer session inspection
        mockMvc.perform(get("/admin/api/auth/session")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.auth_method").value("bearer"))
                .andExpect(jsonPath("$.expires_at").value(nullValue()));

        // GET /admin/api/status
        EnvoyStatusService.EnvoyStatusSnapshot statusSnapshot = new EnvoyStatusService.EnvoyStatusSnapshot(
                START,
                2,
                1,
                3L,
                4L,
                5L,
                new EnvoyStatusService.Telemetry24h(10L, 100L, 50L, 5L, 20L, 80L, 0.8, 1.5, 0.02));
        when(envoyStatusService.getEnvoyStatus()).thenReturn(statusSnapshot);
        when(policyOverrideService.activeOverridesCount()).thenReturn(7);
        when(policyOverrideService.quarantineWarnings()).thenReturn(List.of(
                new CompositePolicyCatalogProvider.QuarantineWarning(
                        "chat", "1001", "toolpack", "\"old\"", "Unknown toolpack", START, "admin")));

        mockMvc.perform(get("/admin/api/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active_cache_sessions").value(2))
                .andExpect(jsonPath("$.pending_wakes").value(3))
                .andExpect(jsonPath("$.telemetry_24h.cache_hit_ratio").value(0.8))
                .andExpect(jsonPath("$.policy_overrides_count").value(7))
                .andExpect(jsonPath("$.quarantined_overrides_count").value(1))
                .andExpect(jsonPath("$.ui_enabled").value(false));

        // Contacts endpoints
        ContactControlService.ContactSummary summary = sampleContactSummary(1001L, false);
        ContactControlService.ContactSummary summaryWithVolume = new ContactControlService.ContactSummary(
                1002L, true, List.of("friend"), "friend", "autonomous", "autonomous", false, false, "Bob", "bob_tg",
                null, null, null, null, 2, 1795975900L, List.of("09:00-23:00"), true, null, null,
                14200L, 12000L, 2200L);
        when(contactControlService.listContacts(List.of("friend"), "autonomous", true, true, true, 7))
                .thenReturn(List.of(summary, summaryWithVolume));
        mockMvc.perform(get("/admin/api/contacts")
                        .param("tags", "friend")
                        .param("mode", "autonomous")
                        .param("paused_only", "true")
                        .param("include_unconfigured", "true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contacts[0].chat_id").value(1001))
                .andExpect(jsonPath("$.contacts[0].volume_7d_chars").doesNotExist())
                .andExpect(jsonPath("$.contacts[1].chat_id").value(1002))
                .andExpect(jsonPath("$.contacts[1].volume_7d_chars").value(14200))
                .andExpect(jsonPath("$.contacts[1].volume_7d_text_chars").value(12000))
                .andExpect(jsonPath("$.contacts[1].volume_7d_transcript_chars").value(2200));

        PolicyOverrideService.ResolvedChatProvenance chatProv = new PolicyOverrideService.ResolvedChatProvenance(
                1001L, List.of("friend"), "friend", List.of(), List.of());
        when(contactControlService.getContact(1001L)).thenReturn(summary);
        when(policyOverrideService.inspectResolvedChat(1001L, List.of("friend"))).thenReturn(chatProv);
        mockMvc.perform(get("/admin/api/contacts/1001")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contact.chat_id").value(1001))
                .andExpect(jsonPath("$.provenance.primary_profile").value("friend"))
                .andExpect(jsonPath("$.effective_honcho_peer_id").value("tg_1001"))
                .andExpect(jsonPath("$.default_honcho_peer_id").value("tg_1001"));

        ContactControlService.ContactSummary patchedSummary = MissionFixtures.contactSummary(
                1001L, true, List.of("friend"), "friend", "shadow_draft", false, "Alice", "alice",
                "shadow_draft", "alice_peer", null, null, 0, 1795975805L, List.of("10:00-23:30"), true, null, null);
        when(contactSettingsService.updateSettings(
                        eq(1001L), eq(List.of("friend")), eq(PolicyMode.SHADOW_DRAFT), eq(false),
                        eq("alice_peer"), eq(false), eq("admin")))
                .thenReturn(new ContactSettings(
                        1001L, true, List.of("friend"), "alice_peer", false, null, null, START, START));
        when(contactControlService.getContact(1001L)).thenReturn(patchedSummary);
        mockMvc.perform(patch("/admin/api/contacts/1001")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "tags": ["friend"],
                                  "external_peer_id": "alice_peer",
                                  "mode_override": "shadow_draft"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contact.chat_id").value(1001))
                .andExpect(jsonPath("$.effective_honcho_peer_id").value("alice_peer"))
                .andExpect(jsonPath("$.default_honcho_peer_id").value("tg_1001"));
        verify(contactSettingsService).updateSettings(
                1001L, List.of("friend"), PolicyMode.SHADOW_DRAFT, false, "alice_peer", false, "admin");

        // Policies dotted path reset + validation 400 + reload + YAML export
        PolicyOverrideService.ScopeProvenance scopeProv = new PolicyOverrideService.ScopeProvenance(
                ScopeType.CHAT, "1001", List.of(), null);
        when(policyOverrideService.resetField(ScopeType.CHAT, "1001", "pickup_curve.min_delay"))
                .thenReturn(scopeProv);
        mockMvc.perform(delete("/admin/api/policies/chat/1001/fields/pickup_curve.min_delay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope_type").value("chat"))
                .andExpect(jsonPath("$.scope_key").value("1001"));
        verify(policyOverrideService).resetField(ScopeType.CHAT, "1001", "pickup_curve.min_delay");

        when(policyOverrideService.patchAndClearScope(
                        eq(ScopeType.DEFAULTS), eq("global"), any(), eq(Set.of()), eq("admin")))
                .thenThrow(new PolicyValidationException("Invalid duration"));
        mockMvc.perform(patch("/admin/api/policies/defaults/global")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fields\":{\"focus.half_life\":\"bad\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Invalid duration"));

        PolicyCatalog emptyCatalog = new PolicyCatalog(
                PolicyFixtures.standardDefaults(),
                Map.of(), Map.of(), Map.of(), Map.of());
        when(policyCatalogProvider.reload()).thenReturn(
                PolicyCatalogProvider.ReloadResult.success(true, emptyCatalog, START));
        mockMvc.perform(post("/admin/api/policies/reload")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reloaded").value(true))
                .andExpect(jsonPath("$.changed").value(true))
                .andExpect(jsonPath("$.quarantine_warnings[0].field_path").value("toolpack"));

        when(policyOverrideService.exportEffectiveYaml()).thenReturn("defaults:\n  typing_patience: 0.5\n");
        mockMvc.perform(get("/admin/api/policies/export")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "application/yaml;charset=UTF-8"))
                .andExpect(header().string(
                        HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"policies-effective.yaml\""))
                .andExpect(content().string("defaults:\n  typing_patience: 0.5\n"));
    }

    @Test
    void servesReadOnlyLastAssembledPromptSnapshotWithoutTriggeringAssembly() throws Exception {
        // Unauthenticated -> 401
        mockMvc.perform(get("/admin/api/contacts/1001/prompt"))
                .andExpect(status().isUnauthorized());

        // Non-positive chat_id -> 400
        mockMvc.perform(get("/admin/api/contacts/0/prompt")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("chat_id must be a positive integer"));

        // No snapshot yet -> available=false without touching ContactControlService
        mockMvc.perform(get("/admin/api/contacts/1001/prompt")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(1001))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.snapshot").doesNotExist());

        // Populate bounded in-memory snapshot and verify all 4 blocks & sanitized media placeholder
        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        var policy = PolicyResolver.forStaticCatalog(catalog).resolve(1001L, List.of("friend"));
        lastPromptSnapshotStore.put(
                RunnerFixtures.promptSnapshot(
                        1001L,
                        START,
                        "sess-1001",
                        policy,
                        List.of(new LlmToolDefinition("send_message", "Send", LlmParameterSchema.ObjectSchema.EMPTY)),
                        "Block 1 rules",
                        "Block 2 profile",
                        List.of(new LlmMessage(
                                LlmMessage.Role.USER,
                                List.of(
                                        new LlmContentPart.TextPart("<conversation_history>hi</conversation_history>"),
                                        new LlmContentPart.ImagePart("image/png", "AAAA")),
                                true,
                                null, List.of())),
                        "<turn_state>now</turn_state>",
                        1,
                        "send_message",
                        new LlmUsage(500, 60, 100, 400, null, 0.0015, 0),
                        null),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(
                                new LlmMessage(
                                        LlmMessage.Role.ASSISTANT,
                                        List.of(LlmFixtures.toolUse(
                                                "SENTINEL_TOOL_USE_ID", "send_message", Map.of("text", "hi"))),
                                        false,
                                        "SENTINEL_REASONING_OFF_REST",
                                        List.of()),
                                new LlmMessage(
                                        LlmMessage.Role.TOOL_RESULT,
                                        List.of(new LlmContentPart.ToolResultPart(
                                                "SENTINEL_TOOL_USE_ID",
                                                "send_message",
                                                "SENTINEL_TOOL_RESULT",
                                                false)),
                                        false,
                                        null,
                                        List.of())),
                        null));

        MvcResult promptResult = mockMvc.perform(get("/admin/api/contacts/1001/prompt")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(1001))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.snapshot.session_key").value("sess-1001"))
                .andExpect(jsonPath("$.snapshot.policy_profile").value("friend"))
                .andExpect(jsonPath("$.snapshot.terminal_action").value("send_message"))
                .andExpect(jsonPath("$.snapshot.tool_names[0]").value("send_message"))
                .andExpect(jsonPath("$.snapshot.block1.text").value("Block 1 rules"))
                .andExpect(jsonPath("$.snapshot.block1.cached").value(true))
                .andExpect(jsonPath("$.snapshot.block2.text").value("Block 2 profile"))
                .andExpect(jsonPath("$.snapshot.block3.message_count").value(1))
                .andExpect(jsonPath("$.snapshot.block3.has_binary_media_placeholders").value(true))
                .andExpect(jsonPath("$.snapshot.block3.messages[0].parts[1].type").value("image"))
                .andExpect(jsonPath("$.snapshot.block3.messages[0].parts[1].mime_type").value("image/png"))
                .andExpect(jsonPath("$.snapshot.block4.text").value("<turn_state>now</turn_state>"))
                .andExpect(jsonPath("$.snapshot.block4.cached").value(false))
                .andExpect(jsonPath("$.snapshot.post_round_messages").doesNotExist())
                .andReturn();

        assertThat(promptResult.getResponse().getContentAsString())
                .doesNotContain("SENTINEL_TOOL_USE_ID")
                .doesNotContain("SENTINEL_REASONING_OFF_REST")
                .doesNotContain("SENTINEL_TOOL_RESULT")
                .doesNotContain("post_round");
    }

    @Test
    void clearsTakeoverBlackoutViaAdminContactsEndpoint() throws Exception {
        mockMvc.perform(delete("/admin/api/contacts/1001/takeover-blackout"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(delete("/admin/api/contacts/0/takeover-blackout")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("chat_id must be a positive integer"));

        when(liveContactControlService.clearTakeoverBlackout(1001L))
                .thenReturn(new ClearTakeoverBlackoutResult(1001L, true, 2));

        mockMvc.perform(delete("/admin/api/contacts/1001/takeover-blackout")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(1001))
                .andExpect(jsonPath("$.cleared").value(true))
                .andExpect(jsonPath("$.reclamped_wakes").value(2));

        verify(liveContactControlService).clearTakeoverBlackout(1001L);
    }

    private static String extractCookieValue(String setCookieHeader) {
        int start = setCookieHeader.indexOf(AdminSessionSigner.COOKIE_NAME + "=");
        assertThat(start).isGreaterThanOrEqualTo(0);
        int valueStart = start + AdminSessionSigner.COOKIE_NAME.length() + 1;
        int end = setCookieHeader.indexOf(';', valueStart);
        return end < 0 ? setCookieHeader.substring(valueStart) : setCookieHeader.substring(valueStart, end);
    }

    private static ContactControlService.ContactSummary sampleContactSummary(long chatId, boolean paused) {
        return MissionFixtures.contactSummary(
                chatId,
                true,
                List.of("friend"),
                "friend",
                "autonomous",
                paused,
                "Alice",
                "alice_tg",
                null,
                null,
                null,
                null,
                0,
                1795975805L,
                List.of("09:00-23:00"),
                true,
                null,
                null);
    }
}
