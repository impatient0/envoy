package com.impatient0.envoy.admin;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mission.ContactControlService;
import com.impatient0.envoy.admin.livemonitor.LiveContactControlService;
import com.impatient0.envoy.admin.livemonitor.LiveContactQueryService;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService.EmojiHintUpdate;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService.PragmaticsCurationResult;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService.ReactionHintUpdate;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService.StickerHintUpdate;
import com.impatient0.envoy.runner.StyleProfileCuratorService;
import com.impatient0.envoy.runner.StyleProfileCuratorService.CurationOutcome;
import com.impatient0.envoy.runner.StyleProfileCuratorService.CurationResult;
import com.impatient0.envoy.runner.StyleProfileCuratorService.ExcerptSelection;
import com.impatient0.envoy.testsupport.AdminTestFixtures;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.state.ChatPragmaticsProfile;
import com.impatient0.envoy.state.ChatPragmaticsProfileRepository;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.state.ChatStyleProfile;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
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
@Import({
        AdminStyleProfileControllerMockMvcTest.MockServicesConfig.class,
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
    private ChatPragmaticsProfileRepository pragmaticsProfileRepository;

    @Autowired
    private StickerEmojiPragmaticsService pragmaticsService;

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

        @Bean
        PolicyCatalogProvider policyCatalogProvider() {
            PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
            return AdminTestFixtures.compositePolicyCatalogProvider(
                    catalog, JSON_MAPPER, Clock.fixed(NOW, ZoneOffset.UTC));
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

        @Bean
        ChatPragmaticsProfileRepository chatPragmaticsProfileRepository() {
            return mock(ChatPragmaticsProfileRepository.class);
        }

        @Bean
        StickerEmojiPragmaticsService stickerEmojiPragmaticsService() {
            return mock(StickerEmojiPragmaticsService.class);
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
                                McpFixtures.styleCandidateMessage(10L, "peer", 1_764_320_000L, "coffee?", null, null, null, List.of()),
                                McpFixtures.styleCandidateMessage(11L, "owner", 1_764_320_010L, "yess", null, null, null, List.of(new MessageReaction("🔥", 1, false)))))),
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

    @Test
    void requiresAuthAndServesPragmaticsEndpoints() throws Exception {
        mockMvc.perform(get("/admin/api/contacts/101/pragmatics"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/admin/api/contacts/0/pragmatics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadRequest());

        when(pragmaticsProfileRepository.findByChatId(101L)).thenReturn(Optional.empty());
        mockMvc.perform(get("/admin/api/contacts/101/pragmatics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(101))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("none"))
                .andExpect(jsonPath("$.stickers").isEmpty())
                .andExpect(jsonPath("$.emojis").isEmpty())
                .andExpect(jsonPath("$.reactions").isEmpty());

        List<CuratedStickerEntry> stickers = List.of(
                new CuratedStickerEntry("stk-1", "ShibaPack", "🐶", false, 7, "when agreeing enthusiastically", "playful", false),
                new CuratedStickerEntry("stk-2", "CatPack", "😼", true, 3, "teasing after a dry joke", "ironic", true));
        List<CuratedEmojiEntry> emojis = List.of(
                new CuratedEmojiEntry("✨", 14, "dry ironic emphasis rather than sincere sparkle", false));
        List<CuratedReactionEntry> reactions = List.of(
                new CuratedReactionEntry("🔥", 11, "genuine hype on food spots or weekend plans", false));
        ChatPragmaticsProfile readyRow = new ChatPragmaticsProfile(
                101L,
                JSON_MAPPER.writeValueAsString(stickers),
                JSON_MAPPER.writeValueAsString(emojis),
                JSON_MAPPER.writeValueAsString(reactions),
                "ready",
                22,
                509L,
                "anthropic/claude-sonnet-5.5",
                NOW.minusSeconds(90),
                false,
                NOW.minusSeconds(90));
        when(pragmaticsProfileRepository.findByChatId(101L)).thenReturn(Optional.of(readyRow));
        when(pragmaticsService.findVisualSummaries(List.of("stk-1", "stk-2")))
                .thenReturn(Map.of("stk-1", "Smiling shiba giving a thumbs up"));

        mockMvc.perform(get("/admin/api/contacts/101/pragmatics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(101))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("ready"))
                .andExpect(jsonPath("$.source_sample_msgs").value(22))
                .andExpect(jsonPath("$.source_latest_msg_id").value(509))
                .andExpect(jsonPath("$.curated_model").value("anthropic/claude-sonnet-5.5"))
                .andExpect(jsonPath("$.stickers[0].sticker_id").value("stk-1"))
                .andExpect(jsonPath("$.stickers[0].visual_summary").value("Smiling shiba giving a thumbs up"))
                .andExpect(jsonPath("$.stickers[0].when_to_use").value("when agreeing enthusiastically"))
                .andExpect(jsonPath("$.stickers[0].disabled").value(false))
                .andExpect(jsonPath("$.stickers[1].sticker_id").value("stk-2"))
                .andExpect(jsonPath("$.stickers[1].animated").value(true))
                .andExpect(jsonPath("$.stickers[1].disabled").value(true))
                .andExpect(jsonPath("$.emojis[0].emoji").value("✨"))
                .andExpect(jsonPath("$.emojis[0].meaning_and_register")
                        .value("dry ironic emphasis rather than sincere sparkle"))
                .andExpect(jsonPath("$.emojis[0].disabled").value(false))
                .andExpect(jsonPath("$.reactions[0].emoji").value("🔥"))
                .andExpect(jsonPath("$.reactions[0].owner_reaction_count").value(11))
                .andExpect(jsonPath("$.reactions[0].when_to_use")
                        .value("genuine hype on food spots or weekend plans"))
                .andExpect(jsonPath("$.reactions[0].disabled").value(false));

        // Manual refresh returns 202 Accepted and delegates to StickerEmojiPragmaticsService.
        when(contactSettingsService.getOrDefault(101L))
                .thenReturn(new ContactSettings(101L, true, List.of("friend"), null, false, null, null, NOW, NOW));
        when(pragmaticsService.triggerManualRefresh(eq(101L), any()))
                .thenReturn(CompletableFuture.completedFuture(
                        new PragmaticsCurationResult(101L, CurationOutcome.READY, true, 1, null)));
        ChatPragmaticsProfile refreshingRow = StateWebhookFixtures.chatPragmaticsProfile(
                101L,
                readyRow.stickersJson(),
                readyRow.emojisJson(),
                "refreshing",
                22,
                509L,
                readyRow.curatedModel(),
                readyRow.curatedAt(),
                false,
                NOW);
        when(pragmaticsProfileRepository.findByChatId(101L)).thenReturn(Optional.of(refreshingRow));

        mockMvc.perform(post("/admin/api/contacts/101/pragmatics/refresh")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.chat_id").value(101))
                .andExpect(jsonPath("$.status").value("refreshing"));
        verify(pragmaticsService).triggerManualRefresh(eq(101L), any());

        // PUT /pragmatics updates pinned flag, hints, and per-item disabled toggles atomically.
        mockMvc.perform(put("/admin/api/contacts/101/pragmatics")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pinned\":true}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(put("/admin/api/contacts/101/pragmatics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        ChatPragmaticsProfile pinnedRow = new ChatPragmaticsProfile(
                101L,
                readyRow.stickersJson(),
                readyRow.emojisJson(),
                readyRow.reactionsJson(),
                "ready",
                22,
                509L,
                readyRow.curatedModel(),
                readyRow.curatedAt(),
                true,
                NOW);
        when(pragmaticsService.updatePersistedProfile(
                        eq(101L),
                        eq(List.of(new StickerHintUpdate("stk-1", "confirming dinner plans", "warm", null))),
                        eq(List.of(new EmojiHintUpdate("✨", "deadpan sarcasm", null))),
                        eq(null),
                        eq(true)))
                .thenReturn(pinnedRow);
        mockMvc.perform(put("/admin/api/contacts/101/pragmatics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "stickers": [{"sticker_id": "stk-1", "when_to_use": "confirming dinner plans", "tone": "warm"}],
                                  "emojis": [{"emoji": "✨", "meaning_and_register": "deadpan sarcasm"}],
                                  "pinned": true
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pinned").value(true));

        // Batch toggle-only PUT updates sticker, emoji, and reaction disabled flags without requiring text fields.
        List<CuratedStickerEntry> toggledStickers = List.of(
                stickers.get(0).withDisabled(true),
                stickers.get(1));
        List<CuratedEmojiEntry> toggledEmojis = List.of(emojis.get(0).withDisabled(true));
        List<CuratedReactionEntry> toggledReactions = List.of(reactions.get(0).withDisabled(true));
        ChatPragmaticsProfile toggledRow = new ChatPragmaticsProfile(
                101L,
                JSON_MAPPER.writeValueAsString(toggledStickers),
                JSON_MAPPER.writeValueAsString(toggledEmojis),
                JSON_MAPPER.writeValueAsString(toggledReactions),
                "ready",
                22,
                509L,
                readyRow.curatedModel(),
                readyRow.curatedAt(),
                false,
                NOW);
        when(pragmaticsService.updatePersistedProfile(
                        eq(101L),
                        eq(List.of(new StickerHintUpdate("stk-1", null, null, true))),
                        eq(List.of(new EmojiHintUpdate("✨", null, true))),
                        eq(List.of(new ReactionHintUpdate("🔥", null, true))),
                        eq(null)))
                .thenReturn(toggledRow);
        mockMvc.perform(put("/admin/api/contacts/101/pragmatics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "stickers": [{"sticker_id": "stk-1", "disabled": true}],
                                  "emojis": [{"emoji": "✨", "disabled": true}],
                                  "reactions": [{"emoji": "🔥", "disabled": true}]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pinned").value(false))
                .andExpect(jsonPath("$.stickers[0].disabled").value(true))
                .andExpect(jsonPath("$.emojis[0].disabled").value(true))
                .andExpect(jsonPath("$.reactions[0].disabled").value(true));

        // Legacy PATCH /pragmatics/stickers/{stickerId} is retired.
        mockMvc.perform(patch("/admin/api/contacts/101/pragmatics/stickers/stk-1")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"disabled\":true}"))
                .andExpect(status().is4xxClientError());

        // DELETE /pragmatics resets persisted profile.
        mockMvc.perform(delete("/admin/api/contacts/101/pragmatics"))
                .andExpect(status().isUnauthorized());

        when(pragmaticsService.deletePersistedProfile(101L)).thenReturn(true);
        mockMvc.perform(delete("/admin/api/contacts/101/pragmatics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(101))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("none"))
                .andExpect(jsonPath("$.pinned").value(false));
        verify(pragmaticsService).deletePersistedProfile(101L);
    }

    @Test
    void servesAndUpdatesReactionOnlyPragmaticsAndPropagatesValidationFailures() throws Exception {
        List<CuratedReactionEntry> reactionsOnly = List.of(
                new CuratedReactionEntry("👍", 9, "brisk logistics acknowledgment with no reply needed", false));
        ChatPragmaticsProfile reactionOnlyRow = new ChatPragmaticsProfile(
                202L,
                "[]",
                "[]",
                JSON_MAPPER.writeValueAsString(reactionsOnly),
                "ready",
                9,
                701L,
                "anthropic/claude-sonnet-5.5",
                NOW.minusSeconds(60),
                false,
                NOW.minusSeconds(60));
        when(pragmaticsProfileRepository.findByChatId(202L)).thenReturn(Optional.of(reactionOnlyRow));

        mockMvc.perform(get("/admin/api/contacts/202/pragmatics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(202))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.stickers").isEmpty())
                .andExpect(jsonPath("$.emojis").isEmpty())
                .andExpect(jsonPath("$.reactions[0].emoji").value("👍"))
                .andExpect(jsonPath("$.reactions[0].owner_reaction_count").value(9))
                .andExpect(jsonPath("$.reactions[0].when_to_use")
                        .value("brisk logistics acknowledgment with no reply needed"));

        List<CuratedReactionEntry> updatedReactions = List.of(
                new CuratedReactionEntry("👍", 9, "confirming schedule updates silently", false));
        ChatPragmaticsProfile updatedRow = new ChatPragmaticsProfile(
                202L,
                "[]",
                "[]",
                JSON_MAPPER.writeValueAsString(updatedReactions),
                "ready",
                9,
                701L,
                "anthropic/claude-sonnet-5.5",
                NOW.minusSeconds(60),
                true,
                NOW);
        when(pragmaticsService.updatePersistedProfile(
                        eq(202L),
                        eq(null),
                        eq(null),
                        eq(List.of(new ReactionHintUpdate("👍", "confirming schedule updates silently", null))),
                        eq(null)))
                .thenReturn(updatedRow);

        mockMvc.perform(put("/admin/api/contacts/202/pragmatics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reactions": [{"emoji": "👍", "when_to_use": "confirming schedule updates silently"}]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.pinned").value(true))
                .andExpect(jsonPath("$.reactions[0].emoji").value("👍"))
                .andExpect(jsonPath("$.reactions[0].when_to_use")
                        .value("confirming schedule updates silently"));

        // Fail-closed rejection of unknown reaction emoji or blank when_to_use propagates as 400.
        when(pragmaticsService.updatePersistedProfile(
                        eq(202L),
                        eq(null),
                        eq(null),
                        eq(List.of(new ReactionHintUpdate("🥳", "unknown", null))),
                        eq(null)))
                .thenThrow(new IllegalArgumentException("Unknown reaction emoji '🥳' for chat_id=202"));

        mockMvc.perform(put("/admin/api/contacts/202/pragmatics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reactions": [{"emoji": "🥳", "when_to_use": "unknown"}]
                                }
                                """))
                .andExpect(status().isBadRequest());

        when(pragmaticsService.updatePersistedProfile(
                        eq(202L),
                        eq(null),
                        eq(null),
                        eq(List.of(new ReactionHintUpdate("👍", "   ", null))),
                        eq(null)))
                .thenThrow(new IllegalArgumentException("when_to_use must not be blank for reaction emoji '👍'"));

        mockMvc.perform(put("/admin/api/contacts/202/pragmatics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reactions": [{"emoji": "👍", "when_to_use": "   "}]
                                }
                                """))
                .andExpect(status().isBadRequest());
    }
}
