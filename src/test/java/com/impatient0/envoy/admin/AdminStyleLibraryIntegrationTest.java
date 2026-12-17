package com.impatient0.envoy.admin;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ContextWindow;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.EmojiContextEntry;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ReactionContextEntry;
import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.state.StyleLibraryRepository;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest
@AutoConfigureMockMvc
@Import(AdminStyleLibraryIntegrationTest.MockUpstreamConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminStyleLibraryIntegrationTest {

    private static final String ADMIN_TOKEN = "integration-style-library-secret";
    private static final String RO_TOKEN = "integration-ro-token";

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    static Path tempDir;

    static Path policiesFile;

    @BeforeAll
    static void copyBaselinePolicies() throws Exception {
        policiesFile = tempDir.resolve("policies.yaml");
        Files.copy(Path.of("config/policies.yaml"), policiesFile);
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("style-lib-it.db").toAbsolutePath());
        registry.add("envoy.policy.config-path", () -> policiesFile.toAbsolutePath().toString());
        registry.add("envoy.admin.token", () -> ADMIN_TOKEN);
        registry.add("envoy.admin.ui-enabled", () -> "false");
        registry.add("envoy.scheduler.enabled", () -> "false");
        registry.add("envoy.missions.deadline-sweep-enabled", () -> "false");
        registry.add("envoy.tg-cadence.base-url", () -> wireMock.baseUrl());
        registry.add("envoy.tg-cadence.ro-token", () -> RO_TOKEN);
    }

    @TestConfiguration
    static class MockUpstreamConfig {

        @Bean
        @Primary
        TgCadenceReadOnlyOperations mockReadOnlyOps() {
            return mock(TgCadenceReadOnlyOperations.class);
        }

        @Bean
        @Primary
        LlmRouter mockLlmRouter() {
            return mock(LlmRouter.class);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TgCadenceReadOnlyOperations readOnlyOps;

    @Autowired
    private LlmRouter llmRouter;

    @Autowired
    private StyleLibraryRepository styleLibraryRepository;

    @Autowired
    private CacheSessionStore cacheSessionStore;

    @Autowired
    private PolicyResolver policyResolver;

    @Autowired
    private JsonMapper jsonMapper;

    @Test
    void fullStyleLibraryLifecycleExtractSaveCloneUpdateExportImportAndReferenceGuardedDelete() throws Exception {
        MvcResult login = mockMvc.perform(post("/admin/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookie = login.getResponse().getCookie(AdminSessionSigner.COOKIE_NAME);

        // 1. Extraction fails with 409 Conflict when defaults.style_curator.model is blank.
        mockMvc.perform(post("/admin/api/style-library/extract")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source_chat_ids\":[101]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("style_curator_unconfigured"));

        // Configure defaults.style_curator.model via /admin/api/policies/defaults/global.
        mockMvc.perform(patch("/admin/api/policies/defaults/global")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fields\":{\"style_curator.model\":\"openai/gpt-curator\"}}"))
                .andExpect(status().isOk());

        // 2. Preview-only multi-chat extraction across chats 101 and 102.
        when(readOnlyOps.getStyleProfile(eq(101L), eq(180), anyInt(), anyInt(), anyInt()))
                .thenReturn(Optional.of(new StyleProfile(
                        12,
                        2L,
                        List.of("👍"),
                        List.of("🔥"),
                        new StyleMetrics(1.2, 18.0, 0.3, 0.5, 0.1, 0.0, 0.1),
                        List.of(new StyleCandidateSnippet("s1", "reply", List.of(
                                McpFixtures.styleCandidateMessage(1L, "peer", 100L, "Hey Alex, call Acme?", null, null, null, List.of()),
                                McpFixtures.styleCandidateMessage(2L, "owner", 110L, "on it, pinging Acme now", 1L, null, null, List.of())))))));
        when(readOnlyOps.getStyleProfile(eq(102L), eq(180), anyInt(), anyInt(), anyInt()))
                .thenReturn(Optional.of(new StyleProfile(
                        8,
                        2L,
                        List.of("👍"),
                        List.of(),
                        new StyleMetrics(1.0, 22.0, 0.1, 0.9, 0.0, 0.0, 0.0),
                        List.of())));
        when(readOnlyOps.getStickerEmojiContext(eq(101L), eq(180), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(new StickerEmojiContextResponse(
                        101L, 0, 1, 2L, List.of(),
                        List.of(new EmojiContextEntry("👍", 4, List.of())),
                        List.of(new ReactionContextEntry("🔥", 2, List.of(new ContextWindow(List.of(
                                McpFixtures.styleCandidateMessage(1L, "peer", 100L, "shipped!", null, null, null,
                                        List.of(new MessageReaction("🔥", 1, true))))))))));
        when(readOnlyOps.getStickerEmojiContext(eq(102L), eq(180), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(StickerEmojiContextResponse.empty(102L));

        when(llmRouter.complete(any())).thenReturn(
                new LlmResponse("id-1", "openai/gpt-curator", """
                        {
                          "pragmatic_notes": ["Direct and polite confirmations"],
                          "excerpts": [
                            {
                              "snippet_id": "c1_s1",
                              "msg_ids": [1, 2],
                              "slot": "quote_reply",
                              "why": "Clear client follow-up",
                              "redactions": [
                                { "msg_id": 1, "target": "Alex", "replacement": "[Name]" },
                                { "msg_id": 1, "target": "Acme", "replacement": "[Company]" },
                                { "msg_id": 2, "target": "Acme", "replacement": "[Company]" }
                              ]
                            }
                          ]
                        }
                        """, null, List.of(), List.of(), "stop", LlmUsage.ZERO, 5L),
                new LlmResponse("id-2", "openai/gpt-curator", """
                        {
                          "stickers": [],
                          "emojis": [{ "emoji": "👍", "meaning_and_register": "Crisp acknowledgment" }],
                          "reactions": [{ "emoji": "🔥", "when_to_use": "Milestone shipped" }]
                        }
                        """, null, List.of(), List.of(), "stop", LlmUsage.ZERO, 5L));

        MvcResult extractRes = mockMvc.perform(post("/admin/api/style-library/extract")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source_chat_ids\":[101,102]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.curated.excerpts[0].messages[0].text").value("Hey [Name], call [Company]?"))
                .andExpect(jsonPath("$.curated.excerpts[0].messages[1].text").value("on it, pinging [Company] now"))
                .andExpect(jsonPath("$.redactions.length()").value(3))
                .andExpect(jsonPath("$.pragmatics.emojis[0].emoji").value("👍"))
                .andReturn();

        // Preview-only: SQLite table remains empty.
        assertThat(styleLibraryRepository.findAll()).isEmpty();

        // 3. Save reviewed extraction draft via POST /admin/api/style-library.
        JsonNode extractedNode = jsonMapper.readTree(extractRes.getResponse().getContentAsString());
        ObjectNode createPayload = jsonMapper.createObjectNode();
        createPayload.put("slug", "client-clean");
        createPayload.put("name", "Client Clean");
        createPayload.put("description", "Extracted from client chats");
        createPayload.set("curated", extractedNode.get("curated"));
        createPayload.set("metrics", extractedNode.get("metrics"));
        createPayload.set("pragmatics", extractedNode.get("pragmatics"));
        createPayload.set("source_meta", extractedNode.get("source_meta"));
        createPayload.set("curated_model", extractedNode.get("curated_model"));

        mockMvc.perform(post("/admin/api/style-library")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(createPayload)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.slug").value("client-clean"));

        // 4. Bind library:client-clean to primary_profile:client & seed active CacheSession.
        mockMvc.perform(patch("/admin/api/policies/primary_profile/client")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"style_profile\":\"library:client-clean\"}"))
                .andExpect(status().isOk());

        var clientPolicy = policyResolver.resolve(301L, List.of("client"));
        assertThat(clientPolicy.styleProfile()).isEqualTo("library:client-clean");
        cacheSessionStore.put(RunnerFixtures.cacheSession(
                301L, "s-301", "tg-301",
                CacheSession.SessionFingerprint.of(clientPolicy, List.of()),
                null, "b1", "b2", 1L, 1L, 100L, Map.of(), List.of(), Instant.now()));

        // 5. PUT update evicts bound CacheSession immediately.
        ObjectNode updatePayload = createPayload.deepCopy();
        updatePayload.remove("slug");
        updatePayload.put("name", "Client Clean Edited");
        mockMvc.perform(put("/admin/api/style-library/client-clean")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(updatePayload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Client Clean Edited"))
                .andExpect(jsonPath("$.referencing_scopes[0].scope_key").value("client"));
        assertThat(cacheSessionStore.peek(301L)).isEmpty();

        // 6. Clone profile -> client-vip.
        mockMvc.perform(post("/admin/api/style-library/client-clean/clone")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"client-vip\",\"name\":\"Client VIP\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.slug").value("client-vip"));

        // 7. Export client-clean & import with WireMock sticker probe (1 present, 1 missing).
        MvcResult exportRes = mockMvc.perform(get("/admin/api/style-library/client-clean/export")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(header().string(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"client-clean.envoy-style.json\""))
                .andExpect(jsonPath("$.schema_version").value(1))
                .andReturn();

        wireMock.stubFor(WireMock.get(urlEqualTo("/media/sticker/stk-live?thumb_only=true"))
                .withHeader("Authorization", equalTo("Bearer " + RO_TOKEN))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {1, 2, 3})));
        wireMock.stubFor(WireMock.get(urlEqualTo("/media/sticker/stk-gone?thumb_only=true"))
                .withHeader("Authorization", equalTo("Bearer " + RO_TOKEN))
                .willReturn(aResponse().withStatus(404).withBody("{\"error\":\"sticker_not_found\"}")));

        ObjectNode bundleNode = (ObjectNode) jsonMapper.readTree(exportRes.getResponse().getContentAsString());
        ObjectNode profileNode = (ObjectNode) bundleNode.get("style_profile");
        ObjectNode pragNode = (ObjectNode) profileNode.get("pragmatics");
        pragNode.set("stickers", jsonMapper.readTree("""
                [
                  { "sticker_id": "stk-live", "owner_send_count": 3, "when_to_use": "hi", "tone": "warm", "disabled": false },
                  { "sticker_id": "stk-gone", "owner_send_count": 2, "when_to_use": "bye", "tone": "warm", "disabled": false }
                ]
                """));
        byte[] importBytes = jsonMapper.writeValueAsString(bundleNode).getBytes(StandardCharsets.UTF_8);

        mockMvc.perform(post("/admin/api/style-library/import?dry_run=true&target_slug=imported-vip")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(importBytes))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dry_run").value(true))
                .andExpect(jsonPath("$.persisted").value(false))
                .andExpect(jsonPath("$.warnings.length()").value(1))
                .andExpect(jsonPath("$.profile.pragmatics.stickers[0].disabled").value(false))
                .andExpect(jsonPath("$.profile.pragmatics.stickers[1].disabled").value(true));
        assertThat(styleLibraryRepository.existsBySlug("imported-vip")).isFalse();

        mockMvc.perform(post("/admin/api/style-library/import?dry_run=false&target_slug=imported-vip")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(importBytes))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.persisted").value(true))
                .andExpect(jsonPath("$.resolved_slug").value("imported-vip"));
        assertThat(styleLibraryRepository.existsBySlug("imported-vip")).isTrue();

        // 8. Reference-guarded DELETE returns 409, and ?force=true clears override & resets policy.
        mockMvc.perform(delete("/admin/api/style-library/client-clean")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("style_library_referenced"))
                .andExpect(jsonPath("$.referencing_scopes[0].scope_key").value("client"));

        mockMvc.perform(delete("/admin/api/style-library/client-clean?force=true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cleared_override_count").value(1));

        assertThat(policyResolver.resolve(301L, List.of("client")).styleProfile()).isEqualTo("curator");
    }
}
