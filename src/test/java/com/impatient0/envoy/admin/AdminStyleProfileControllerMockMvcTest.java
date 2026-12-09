package com.impatient0.envoy.admin;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mission.ContactControlService;
import com.impatient0.envoy.mission.LiveContactService;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.StyleProfileCuratorService;
import com.impatient0.envoy.runner.StyleProfileCuratorService.CurationOutcome;
import com.impatient0.envoy.runner.StyleProfileCuratorService.CurationResult;
import com.impatient0.envoy.runner.StyleProfileCuratorService.ExcerptSelection;
import com.impatient0.envoy.state.ChatStyleProfile;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

@WebMvcTest({
        AdminContactsController.class,
        AdminExceptionHandler.class
})
@Import({AdminConfiguration.class, AdminStyleProfileControllerMockMvcTest.MockServicesConfig.class})
@TestPropertySource(properties = {
        "envoy.admin.token=test-admin-secret",
        "envoy.admin.ui-enabled=false",
        "envoy.admin.cookie-secure=auto",
        "envoy.admin.session-ttl=1h"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AdminStyleProfileControllerMockMvcTest {

    private static final String ADMIN_TOKEN = "test-admin-secret";
    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ChatStyleProfileRepository styleProfileRepository;

    @Autowired
    private StyleProfileCuratorService styleProfileCuratorService;

    @Autowired
    private ContactSettingsService contactSettingsService;

    @TestConfiguration
    static class MockServicesConfig {

        @Bean
        Clock clock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }

        @Bean
        JsonMapper jsonMapper() {
            return JSON_MAPPER;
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
        LastPromptSnapshotStore lastPromptSnapshotStore() {
            return new LastPromptSnapshotStore();
        }

        @Bean
        LiveContactService liveContactService() {
            return mock(LiveContactService.class);
        }

        @Bean
        PolicyCatalogProvider policyCatalogProvider() {
            PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
            return PolicyCatalogProvider.staticCatalog(catalog);
        }

        @Bean
        PolicyResolver policyResolver(PolicyCatalogProvider provider) {
            return new PolicyResolver(provider);
        }

        @Bean
        ChatStyleProfileRepository chatStyleProfileRepository() {
            return mock(ChatStyleProfileRepository.class);
        }

        @Bean
        StyleProfileCuratorService styleProfileCuratorService() {
            return mock(StyleProfileCuratorService.class);
        }
    }

    @Test
    void requiresAuthAndServesStyleProfileGetAndManualRefreshEndpoints() throws Exception {
        mockMvc.perform(get("/admin/api/contacts/101/style-profile"))
                .andExpect(status().isUnauthorized());

        when(styleProfileRepository.findByChatId(101L)).thenReturn(Optional.empty());
        mockMvc.perform(get("/admin/api/contacts/101/style-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(101))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("none"));

        CuratedStyleProfile curated = new CuratedStyleProfile(
                List.of("Splits replies into 2 lowercase bubbles"),
                List.of(new CuratedStyleExcerpt(
                        "s1",
                        "multi_bubble_reply",
                        "classic cadence",
                        List.of(
                                new StyleCandidateMessage(10L, "peer", 1_764_320_000L, "coffee?", null, null, null, List.of()),
                                new StyleCandidateMessage(11L, "owner", 1_764_320_010L, "yess", null, null, null, List.of(new MessageReaction("🔥", 1, false)))))),
                List.of(),
                List.of("🔥"));
        StyleMetrics metrics = new StyleMetrics(2.1, 18, 0.9, 0.05, 0.04, 0.0, 0.15);
        ChatStyleProfile readyRow = new ChatStyleProfile(
                101L,
                JSON_MAPPER.writeValueAsString(curated),
                JSON_MAPPER.writeValueAsString(metrics),
                "ready",
                45,
                11L,
                "anthropic/claude-sonnet-5.5",
                NOW.minusSeconds(120),
                false,
                NOW.minusSeconds(120));
        when(styleProfileRepository.findByChatId(101L)).thenReturn(Optional.of(readyRow));

        mockMvc.perform(get("/admin/api/contacts/101/style-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(101))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("ready"))
                .andExpect(jsonPath("$.source_sample_turns").value(45))
                .andExpect(jsonPath("$.source_latest_msg_id").value(11))
                .andExpect(jsonPath("$.curated_model").value("anthropic/claude-sonnet-5.5"))
                .andExpect(jsonPath("$.metrics.mean_bubbles").value(2.1))
                .andExpect(jsonPath("$.curated.pragmatic_notes[0]").value("Splits replies into 2 lowercase bubbles"))
                .andExpect(jsonPath("$.curated.excerpts[0].messages[1].text").value("yess"));

        // Manual refresh returns 202 Accepted and delegates to StyleProfileCuratorService.
        when(contactSettingsService.getOrDefault(101L))
                .thenReturn(new ContactSettings(101L, true, List.of("friend"), null, false, null, null, NOW, NOW));
        when(styleProfileCuratorService.triggerManualRefresh(eq(101L), any()))
                .thenReturn(CompletableFuture.completedFuture(
                        new CurationResult(101L, CurationOutcome.READY, true, null)));
        ChatStyleProfile refreshingRow = new ChatStyleProfile(
                101L,
                readyRow.curatedJson(),
                readyRow.metricsJson(),
                "refreshing",
                45,
                11L,
                readyRow.curatedModel(),
                readyRow.curatedAt(),
                false,
                NOW);
        when(styleProfileRepository.findByChatId(101L)).thenReturn(Optional.of(refreshingRow));

        mockMvc.perform(post("/admin/api/contacts/101/style-profile/refresh")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.chat_id").value(101))
                .andExpect(jsonPath("$.status").value("refreshing"));
        verify(styleProfileCuratorService).triggerManualRefresh(eq(101L), any());

        mockMvc.perform(post("/admin/api/contacts/0/style-profile/refresh")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadRequest());

        // PUT /style-profile auth, validation, and delegation.
        mockMvc.perform(put("/admin/api/contacts/101/style-profile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pinned\":true}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(put("/admin/api/contacts/0/style-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pinned\":true}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(put("/admin/api/contacts/101/style-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        ChatStyleProfile updatedRow = new ChatStyleProfile(
                101L,
                readyRow.curatedJson(),
                readyRow.metricsJson(),
                "ready",
                45,
                11L,
                readyRow.curatedModel(),
                readyRow.curatedAt(),
                true,
                NOW);
        when(styleProfileCuratorService.updatePersistedProfile(
                        eq(101L),
                        eq(List.of("Updated note")),
                        eq(List.of(new ExcerptSelection("s1", List.of(10L, 11L)))),
                        eq(true)))
                .thenReturn(updatedRow);

        mockMvc.perform(put("/admin/api/contacts/101/style-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "pragmatic_notes": ["Updated note"],
                                  "excerpts": [{"snippet_id": "s1", "msg_ids": [10, 11]}],
                                  "pinned": true
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(101))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.pinned").value(true));

        // DELETE /style-profile auth, validation, and empty response.
        mockMvc.perform(delete("/admin/api/contacts/101/style-profile"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(delete("/admin/api/contacts/0/style-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadRequest());

        when(styleProfileCuratorService.deletePersistedProfile(101L)).thenReturn(true);
        mockMvc.perform(delete("/admin/api/contacts/101/style-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(101))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("none"))
                .andExpect(jsonPath("$.pinned").value(false));
        verify(styleProfileCuratorService).deletePersistedProfile(101L);
    }
}
