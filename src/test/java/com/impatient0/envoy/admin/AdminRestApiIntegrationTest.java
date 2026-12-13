package com.impatient0.envoy.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.PromptAssembler;
import com.impatient0.envoy.runner.PromptResourceLoader;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.state.ChatStyleProfile;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import com.impatient0.envoy.state.PolicyOverride;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.testsupport.McpFixtures;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.json.JsonMapper;

// Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
// WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminRestApiIntegrationTest {

    private static final String ADMIN_TOKEN = "integration-admin-secret";

    @TempDir
    static Path tempDir;

    static Path policiesFile;
    static Path ownerProfileFile;

    @BeforeAll
    static void copyBaselinePolicies() throws Exception {
        policiesFile = tempDir.resolve("policies.yaml");
        Files.copy(Path.of("config/policies.yaml"), policiesFile);
        ownerProfileFile = tempDir.resolve("owner-profile.md");
        Files.writeString(ownerProfileFile, "Disk Name: Ivan\nDisk Boundary: No crypto.");
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("admin-it.db").toAbsolutePath());
        registry.add("envoy.policy.config-path", () -> policiesFile.toAbsolutePath().toString());
        registry.add("envoy.runner.owner-profile-path", () -> ownerProfileFile.toAbsolutePath().toString());
        registry.add("envoy.admin.token", () -> ADMIN_TOKEN);
        registry.add("envoy.admin.ui-enabled", () -> "true");
        registry.add("envoy.scheduler.enabled", () -> "false");
        registry.add("envoy.missions.deadline-sweep-enabled", () -> "false");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private PolicyOverrideRepository policyOverrideRepository;

    @Autowired
    private PolicyLoader policyLoader;

    @Autowired
    private ShadowDraftRepository shadowDraftRepository;

    @Autowired
    private ChatStyleProfileRepository chatStyleProfileRepository;

    @Autowired
    private CacheSessionStore cacheSessionStore;

    @Autowired
    private PolicyResolver policyResolver;

    @Autowired
    private PromptResourceLoader promptResourceLoader;

    @Autowired
    private PromptAssembler promptAssembler;

    @Autowired
    private JsonMapper jsonMapper;

    @Test
    void endToEndCookieWorkflowContactsPoliciesQuarantineReloadAndExport() throws Exception {
        // 1. Login and capture cookie
        MvcResult login = mockMvc.perform(post("/admin/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookie = new Cookie(
                AdminSessionSigner.COOKIE_NAME,
                extractCookieValue(login.getResponse().getHeader(HttpHeaders.SET_COOKIE)));

        // 2. Patch contact settings & mode -> updated_by = "admin", provenance reflects sqlite_override
        mockMvc.perform(patch("/admin/api/contacts/5501")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "tags": ["friend"],
                                  "external_peer_id": "friend_5501",
                                  "mode_override": "shadow_draft"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contact.chat_id").value(5501))
                .andExpect(jsonPath("$.contact.policy_profile").value("friend"))
                .andExpect(jsonPath("$.contact.policy_mode").value("shadow_draft"))
                .andExpect(jsonPath("$.contact.mode_override").value("shadow_draft"))
                .andExpect(jsonPath("$.contact.external_peer_id").value("friend_5501"))
                .andExpect(jsonPath("$.provenance.fields[?(@.field_path=='mode')].source_tier")
                        .value(hasItem("sqlite_override")))
                .andExpect(jsonPath("$.provenance.fields[?(@.field_path=='mode')].updated_by")
                        .value(hasItem("admin")));

        PolicyOverride persistedMode = policyOverrideRepository
                .findOne("chat", "5501", "mode")
                .orElseThrow();
        assertThat(persistedMode.updatedBy()).isEqualTo("admin");

        // 3. Pause and resume contact
        mockMvc.perform(post("/admin/api/contacts/5501/pause")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"manual_admin_hold\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.autonomy_paused").value(true))
                .andExpect(jsonPath("$.autonomy_paused_reason").value("manual_admin_hold"));

        mockMvc.perform(post("/admin/api/contacts/5501/resume")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.autonomy_paused").value(false));

        // 4. Patch 3-tier policies + dotted field reset + scope reset
        mockMvc.perform(patch("/admin/api/policies/defaults/global")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fields\":{\"typing_patience\":0.75}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fields[?(@.field_path=='typing_patience')].effective_value")
                        .value(hasItem(0.75)));

        mockMvc.perform(patch("/admin/api/policies/chat/5501")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "fields": {
                                    "pickup_curve.min_delay": "45s",
                                    "pickup_curve.max_delay": "3m"
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fields[?(@.field_path=='pickup_curve.min_delay')].overridden")
                        .value(hasItem(true)));

        // Inspect GET /admin/api/policies with schema metadata & provenance
        mockMvc.perform(get("/admin/api/policies").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.defaults.scope_type").value("defaults"))
                .andExpect(jsonPath("$.primary_profiles.friend.scope_key").value("friend"))
                .andExpect(jsonPath("$.chat_overrides['5501'].scope_key").value("5501"))
                .andExpect(jsonPath("$.toolpacks").isMap())
                .andExpect(jsonPath("$.schema.defaults").isArray())
                .andExpect(jsonPath("$.schema.chat[?(@.field_path=='mode')].enum_values")
                        .isNotEmpty())
                .andExpect(jsonPath("$.schema.chat[?(@.field_path=='mode')].mcp_writable")
                        .value(hasItem(true)))
                .andExpect(jsonPath("$.schema.chat[?(@.field_path=='toolpack')].mcp_writable")
                        .value(hasItem(false)));

        // Delete dotted leaf path
        mockMvc.perform(delete("/admin/api/policies/chat/5501/fields/pickup_curve.min_delay")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fields[?(@.field_path=='pickup_curve.min_delay')].overridden")
                        .value(hasItem(false)));

        // Invalid policy write -> 400 Bad Request
        mockMvc.perform(patch("/admin/api/policies/chat/5501")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fields\":{\"toolpack\":\"does_not_exist\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        // Export effective YAML parses cleanly via PolicyLoader
        MvcResult exportResult = mockMvc.perform(get("/admin/api/policies/export").cookie(cookie))
                .andExpect(status().isOk())
                .andReturn();
        PolicyCatalog exportedCatalog = policyLoader.loadYaml(exportResult.getResponse().getContentAsString());
        assertThat(exportedCatalog.defaults().typingPatience()).isEqualTo(0.75);
        assertThat(exportedCatalog.chatOverrides().get(5501L).mode()).isEqualTo(PolicyMode.SHADOW_DRAFT);

        // 5. Simulate upstream YAML drift / invalid persisted override row -> reload surfaces quarantine warning & status count
        policyOverrideRepository.upsert(new PolicyOverride(
                "chat", "5501", "toolpack", "\"removed_pack\"", Instant.now(), "seed"));
        mockMvc.perform(post("/admin/api/policies/reload")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reloaded").value(true))
                .andExpect(jsonPath("$.quarantine_warnings[0].field_path").value("toolpack"));

        mockMvc.perform(get("/admin/api/status").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.policy_overrides_count").value(3))
                .andExpect(jsonPath("$.quarantined_overrides_count").value(1))
                .andExpect(jsonPath("$.ui_enabled").value(true));

        // Clean up chat scope override via DELETE /admin/api/policies/{scopeType}/{scopeKey}
        mockMvc.perform(delete("/admin/api/policies/chat/5501")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reset").value(true));
        mockMvc.perform(get("/admin/api/status").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.policy_overrides_count").value(1))
                .andExpect(jsonPath("$.quarantined_overrides_count").value(0));
    }

    @Test
    void liveMonitorAndDraftEndpointsResolveCleanlyInSpringBootContext() throws Exception {
        String draftId = "it-draft-5502";
        shadowDraftRepository.insert(new ShadowDraft(
                draftId, 5502L, "[\"hello there\"]", "review", "pending", 100L, Instant.now(), null));

        // 1. Global live summary & per-contact live view (degrades gracefully without tg-cadence)
        mockMvc.perform(get("/admin/api/live/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pending_drafts[?(@.draft_id=='" + draftId + "')]").isNotEmpty());

        mockMvc.perform(get("/admin/api/contacts/5502/live")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(5502))
                .andExpect(jsonPath("$.connector.reachable").value(false))
                .andExpect(jsonPath("$.pending_drafts[0].draft_id").value(draftId));

        // 2. Wake on default ignore contact -> 409 contact_ignored
        mockMvc.perform(post("/admin/api/contacts/5502/wake")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("contact_ignored"));

        // 3. Cancel turn & evict session
        mockMvc.perform(post("/admin/api/contacts/5502/cancel-turn")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(5502));

        mockMvc.perform(delete("/admin/api/contacts/5502/session")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evicted").value(false));

        // 4. Draft discard, duplicate discard -> 409, missing draft -> 404
        mockMvc.perform(delete("/admin/api/drafts/" + draftId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("discarded"));

        mockMvc.perform(delete("/admin/api/drafts/" + draftId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("draft_already_resolved"));

        mockMvc.perform(post("/admin/api/drafts/does-not-exist/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("draft_not_found"));
    }

    @Test
    void favoriteContactsPersistOrderDeduplicateValidateAndExposeInContactsList() throws Exception {
        // Initially empty
        mockMvc.perform(get("/admin/api/contacts/favorites")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_ids").isEmpty());

        // Set ordered favorites (including duplicate & unconfigured chat ID 9902)
        mockMvc.perform(put("/admin/api/contacts/favorites")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chat_ids\":[9902, 5501, 9902]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_ids[0]").value(9902))
                .andExpect(jsonPath("$.chat_ids[1]").value(5501))
                .andExpect(jsonPath("$.chat_ids.length()").value(2));

        // Returned in GET /admin/api/contacts without creating a chat_settings row for 9902
        mockMvc.perform(get("/admin/api/contacts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.favorite_chat_ids[0]").value(9902))
                .andExpect(jsonPath("$.favorite_chat_ids[1]").value(5501))
                .andExpect(jsonPath("$.contacts[?(@.chat_id==9902)]").isEmpty());

        // include_unconfigured=true on the admin endpoint degrades gracefully when tg-cadence is unavailable
        mockMvc.perform(get("/admin/api/contacts")
                        .param("include_unconfigured", "true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.favorite_chat_ids[0]").value(9902));

        // Reorder favorites
        mockMvc.perform(put("/admin/api/contacts/favorites")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chat_ids\":[5501, 9902]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_ids[0]").value(5501))
                .andExpect(jsonPath("$.chat_ids[1]").value(9902));

        // Validation rejects non-positive chat_id and missing chat_ids
        mockMvc.perform(put("/admin/api/contacts/favorites")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chat_ids\":[5501, 0]}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(put("/admin/api/contacts/favorites")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        // Clear all favorites
        mockMvc.perform(put("/admin/api/contacts/favorites")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chat_ids\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_ids").isEmpty());
    }

    @Test
    void styleProfilePutDeleteAndDefaultsInstructionsOverrideWorkEndToEnd() throws Exception {
        long chatId = 5509L;
        Instant now = Instant.parse("2026-12-09T12:00:00Z");
        CuratedStyleProfile initial = new CuratedStyleProfile(
                List.of("Keeps replies lowercase", "Splits into 2 bubbles"),
                List.of(
                        new CuratedStyleExcerpt(
                                "s1",
                                "multi_bubble_reply",
                                "two-bubble cadence",
                                List.of(
                                        McpFixtures.styleCandidateMessage(10L, "peer", 1_764_320_000L, "coffee?", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(11L, "owner", 1_764_320_010L, "yeah", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(12L, "owner", 1_764_320_012L, "at 5?", null, null, null, List.of()))),
                        new CuratedStyleExcerpt(
                                "s2",
                                "quote_reply",
                                "quote reply habit",
                                List.of(
                                        McpFixtures.styleCandidateMessage(20L, "peer", 1_764_321_000L, "location?", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(21L, "owner", 1_764_321_010L, "cafe blu", 20L, null, null, List.of(new MessageReaction("👍", 1, false)))))),
                List.of("😂"),
                List.of("👍"));
        chatStyleProfileRepository.upsert(new ChatStyleProfile(
                chatId,
                jsonMapper.writeValueAsString(initial),
                jsonMapper.writeValueAsString(new StyleMetrics(2.0, 14, 0.9, 0.0, 0.05, 0.0, 0.12)),
                "ready",
                25,
                21L,
                "curator-model",
                now,
                false,
                now));

        var policy = policyResolver.resolve(chatId, List.of("friend"));
        CacheSession session = RunnerFixtures.cacheSession(
                chatId,
                "sess-" + chatId,
                "sticky-" + chatId,
                CacheSession.SessionFingerprint.of(policy, List.of()),
                null,
                "b1",
                "b2",
                1L,
                21L,
                1_764_321_010L,
                Map.of(),
                List.of(LlmMessage.userText("hi")),
                now);

        // 1. Pure pin toggle updates pinned=true WITHOUT evicting CacheSession.
        cacheSessionStore.put(session);
        mockMvc.perform(put("/admin/api/contacts/" + chatId + "/style-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pinned\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pinned").value(true))
                .andExpect(jsonPath("$.curated.excerpts.length()").value(2));
        assertThat(cacheSessionStore.peek(chatId)).isPresent();

        // 2. Partial PUT editing notes, reordering excerpts, and trimming bubble 12 from s1 evicts CacheSession.
        mockMvc.perform(put("/admin/api/contacts/" + chatId + "/style-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "pragmatic_notes": ["  - Edited note 1 ", "edited note 1", "Edited note 2"],
                                  "excerpts": [
                                    {"snippet_id": "s2", "msg_ids": [20, 21]},
                                    {"snippet_id": "s1", "msg_ids": [10, 11]}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pinned").value(true))
                .andExpect(jsonPath("$.curated.pragmatic_notes[0]").value("Edited note 1"))
                .andExpect(jsonPath("$.curated.pragmatic_notes[1]").value("Edited note 2"))
                .andExpect(jsonPath("$.curated.excerpts[0].snippet_id").value("s2"))
                .andExpect(jsonPath("$.curated.excerpts[1].snippet_id").value("s1"))
                .andExpect(jsonPath("$.curated.excerpts[1].messages.length()").value(2))
                .andExpect(jsonPath("$.curated.excerpts[1].why").value("two-bubble cadence"));
        assertThat(cacheSessionStore.peek(chatId)).isEmpty();

        // 3. Invalid msg_id returns 400 Bad Request.
        mockMvc.perform(put("/admin/api/contacts/" + chatId + "/style-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"excerpts\":[{\"snippet_id\":\"s1\",\"msg_ids\":[10,999]}]}"))
                .andExpect(status().isBadRequest());

        // 4. DELETE resets row and evicts active CacheSession.
        cacheSessionStore.put(session);
        mockMvc.perform(delete("/admin/api/contacts/" + chatId + "/style-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(chatId))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("none"))
                .andExpect(jsonPath("$.pinned").value(false));
        assertThat(chatStyleProfileRepository.findByChatId(chatId)).isEmpty();
        assertThat(cacheSessionStore.peek(chatId)).isEmpty();

        // 5. PATCH /admin/api/policies/defaults/global updates style_curator.instructions cleanly.
        mockMvc.perform(patch("/admin/api/policies/defaults/global")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"style_curator.instructions\":\"Focus on dry humor\\nNever quote metrics\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fields[?(@.field_path=='style_curator.instructions')].overridden")
                        .value(hasItem(true)));
    }

    @Test
    void endToEndOwnerProfileAdminRestLivePromptResolutionAndOptInSessionEviction() throws Exception {
        long chatId = 9912L;
        Instant now = Instant.parse("2026-12-14T00:00:00Z");
        var policy = policyResolver.resolve(chatId, List.of("friend"));
        cacheSessionStore.put(RunnerFixtures.cacheSession(
                chatId,
                "sess-" + chatId,
                "sticky-" + chatId,
                CacheSession.SessionFingerprint.of(policy, List.of()),
                null,
                "b1",
                "b2",
                1L,
                1L,
                1_764_321_000L,
                Map.of(),
                List.of(LlmMessage.userText("hi")),
                now));

        // 1. Baseline GET /admin/api/owner-profile reflects disk file + active cache session
        mockMvc.perform(get("/admin/api/owner-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effective_content").value("Disk Name: Ivan\nDisk Boundary: No crypto."))
                .andExpect(jsonPath("$.baseline_content").value("Disk Name: Ivan\nDisk Boundary: No crypto."))
                .andExpect(jsonPath("$.baseline_exists").value(true))
                .andExpect(jsonPath("$.overridden").value(false))
                .andExpect(jsonPath("$.source").value("file"))
                .andExpect(jsonPath("$.active_cache_sessions").value(1));

        // 3. PUT without evict_active_sessions preserves warm CacheSession, updates PromptResourceLoader + Block1 span
        mockMvc.perform(put("/admin/api/owner-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"SQLite Name: Ivan\\nSQLite Rule: Keep brief.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effective_content").value("SQLite Name: Ivan\nSQLite Rule: Keep brief."))
                .andExpect(jsonPath("$.overridden").value(true))
                .andExpect(jsonPath("$.source").value("sqlite"))
                .andExpect(jsonPath("$.updated_by").value("admin"))
                .andExpect(jsonPath("$.evicted_sessions").value(0))
                .andExpect(jsonPath("$.active_cache_sessions").value(1));
        assertThat(cacheSessionStore.peek(chatId)).isPresent();

        PromptResourceLoader.ResolvedOwnerProfile resolved = promptResourceLoader.resolveOwnerProfile();
        assertThat(resolved.content()).isEqualTo("SQLite Name: Ivan\nSQLite Rule: Keep brief.");
        assertThat(resolved.source()).isEqualTo("sqlite");
        PromptAssembler.AssembledBlock sqliteBlock1 = promptAssembler.buildBlock1WithSpans(
                promptResourceLoader.runtimeRules(), resolved.content(), resolved.source());
        assertThat(sqliteBlock1.sources())
                .anySatisfy(src -> {
                    assertThat(src.sourceId()).isEqualTo("static:owner_profile");
                    assertThat(src.label()).isEqualTo("envoy.db · owner_profile (override)");
                });

        // 4. PUT with evict_active_sessions=true evicts warm CacheSession
        mockMvc.perform(put("/admin/api/owner-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Urgent SQLite Rule\",\"evict_active_sessions\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evicted_sessions").value(1))
                .andExpect(jsonPath("$.active_cache_sessions").value(0));
        assertThat(cacheSessionStore.peek(chatId)).isEmpty();

        // 5. DELETE restores disk baseline + file provenance and optionally evicts active sessions
        cacheSessionStore.put(RunnerFixtures.cacheSession(
                chatId,
                "sess-" + chatId + "-2",
                "sticky-" + chatId,
                CacheSession.SessionFingerprint.of(policy, List.of()),
                null,
                "b1",
                "b2",
                1L,
                1L,
                1_764_321_000L,
                Map.of(),
                List.of(LlmMessage.userText("hi")),
                now));
        mockMvc.perform(delete("/admin/api/owner-profile?evict_active_sessions=true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.overridden").value(false))
                .andExpect(jsonPath("$.source").value("file"))
                .andExpect(jsonPath("$.effective_content").value("Disk Name: Ivan\nDisk Boundary: No crypto."))
                .andExpect(jsonPath("$.evicted_sessions").value(1))
                .andExpect(jsonPath("$.active_cache_sessions").value(0));

        PromptResourceLoader.ResolvedOwnerProfile restored = promptResourceLoader.resolveOwnerProfile();
        PromptAssembler.AssembledBlock fileBlock1 = promptAssembler.buildBlock1WithSpans(
                promptResourceLoader.runtimeRules(), restored.content(), restored.source());
        assertThat(fileBlock1.sources())
                .anySatisfy(src -> {
                    assertThat(src.sourceId()).isEqualTo("static:owner_profile");
                    assertThat(src.label()).isEqualTo("file · config/owner-profile.md");
                });
    }

    private static String extractCookieValue(String setCookieHeader) {
        int start = setCookieHeader.indexOf(AdminSessionSigner.COOKIE_NAME + "=");
        int valueStart = start + AdminSessionSigner.COOKIE_NAME.length() + 1;
        int end = setCookieHeader.indexOf(';', valueStart);
        return end < 0 ? setCookieHeader.substring(valueStart) : setCookieHeader.substring(valueStart, end);
    }
}
