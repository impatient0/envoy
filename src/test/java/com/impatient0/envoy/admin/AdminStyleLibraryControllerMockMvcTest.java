package com.impatient0.envoy.admin;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.admin.livemonitor.LiveContactQueryService;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.runner.StyleLibraryService;
import com.impatient0.envoy.runner.StyleLibraryService.DeleteResult;
import com.impatient0.envoy.runner.StyleLibraryService.ScopeReference;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryConflictException;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryDetail;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryNotFoundException;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibrarySummary;
import com.impatient0.envoy.runner.StyleLibraryTransferService;
import com.impatient0.envoy.runner.StyleLibraryTransferService.ExportBundle;
import com.impatient0.envoy.runner.StyleLibraryTransferService.ExportPragmatics;
import com.impatient0.envoy.runner.StyleLibraryTransferService.ExportedStyleProfile;
import com.impatient0.envoy.runner.StyleLibraryTransferService.ImportResult;
import com.impatient0.envoy.runner.StyleProfileExtractorService;
import com.impatient0.envoy.runner.StyleProfileExtractorService.ExtractionPreview;
import com.impatient0.envoy.runner.StyleProfileExtractorService.RedactionHighlight;
import com.impatient0.envoy.runner.StyleProfileExtractorService.StyleExtractionException;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedStyleProfile;
import com.impatient0.envoy.testsupport.AdminTestFixtures;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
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
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.json.JsonMapper;

@WebMvcTest({
        AdminAuthController.class,
        AdminStyleLibraryController.class,
        AdminExceptionHandler.class
})
@Import({
        AdminStyleLibraryControllerMockMvcTest.MockServicesConfig.class,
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
class AdminStyleLibraryControllerMockMvcTest {

    private static final String ADMIN_TOKEN = "test-admin-secret";
    private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private StyleLibraryService styleLibraryService;

    @Autowired
    private StyleProfileExtractorService extractorService;

    @Autowired
    private StyleLibraryTransferService transferService;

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
        StyleLibraryService styleLibraryService() {
            return mock(StyleLibraryService.class);
        }

        @Bean
        StyleProfileExtractorService styleProfileExtractorService() {
            return mock(StyleProfileExtractorService.class);
        }

        @Bean
        StyleLibraryTransferService styleLibraryTransferService() {
            return mock(StyleLibraryTransferService.class);
        }

        @Bean
        LiveContactQueryService liveContactQueryService() {
            return mock(LiveContactQueryService.class);
        }
    }

    @Test
    void requiresAuthAndCsrfAndSupportsListGetCreateUpdateClone() throws Exception {
        mockMvc.perform(get("/admin/api/style-library"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(styleLibraryService, extractorService, transferService);

        MvcResult login = mockMvc.perform(post("/admin/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookie = login.getResponse().getCookie(AdminSessionSigner.COOKIE_NAME);

        // Cookie mutating request without X-Envoy-Admin-Request fails with 403.
        mockMvc.perform(post("/admin/api/style-library")
                        .cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"blank-1\",\"name\":\"Blank\"}"))
                .andExpect(status().isForbidden());

        StyleLibrarySummary summary = new StyleLibrarySummary(
                "client-warm", "Client Warm", "Polite", "manual",
                2, 1, 0, 1, 0,
                List.of(new ScopeReference(ScopeType.PRIMARY_PROFILE, "client", ScopeReference.SOURCE_SQLITE_OVERRIDE)),
                NOW, NOW);
        when(styleLibraryService.list()).thenReturn(List.of(summary));

        mockMvc.perform(get("/admin/api/style-library").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profiles[0].slug").value("client-warm"))
                .andExpect(jsonPath("$.profiles[0].note_count").value(2))
                .andExpect(jsonPath("$.profiles[0].referencing_scopes[0].scope_type").value("primary_profile"))
                .andExpect(jsonPath("$.profiles[0].referencing_scopes[0].scope_key").value("client"));

        StyleLibraryDetail detail = new StyleLibraryDetail(
                "client-warm",
                "Client Warm",
                "Polite",
                new CuratedStyleProfile(List.of("Warm"), List.of(), List.of("👍"), List.of()),
                new StyleMetrics(1.2, 20.0, 0.2, 0.6, 0.1, 0.0, 0.1),
                new CuratedPragmaticsProfile(List.of(), List.of(new CuratedEmojiEntry("👍", 3, "Ack", false)), List.of()),
                JSON_MAPPER.createObjectNode().put("source_chat_count", 1),
                "manual",
                List.of(),
                NOW,
                NOW);
        when(styleLibraryService.findBySlug("client-warm")).thenReturn(Optional.of(detail));
        when(styleLibraryService.findBySlug("missing-slug")).thenReturn(Optional.empty());

        mockMvc.perform(get("/admin/api/style-library/client-warm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slug").value("client-warm"))
                .andExpect(jsonPath("$.curated.pragmatic_notes[0]").value("Warm"));

        mockMvc.perform(get("/admin/api/style-library/missing-slug")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("style_library_not_found"));

        when(styleLibraryService.create(eq("blank-1"), any())).thenReturn(detail);
        mockMvc.perform(post("/admin/api/style-library")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"blank-1\",\"name\":\"Blank\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.slug").value("client-warm"));

        when(styleLibraryService.update(eq("client-warm"), any())).thenReturn(detail);
        mockMvc.perform(put("/admin/api/style-library/client-warm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Client Warm",
                                  "description": "Updated",
                                  "curated": { "pragmatic_notes": ["Warm"], "excerpts": [] }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slug").value("client-warm"));

        StyleLibraryDetail cloned = new StyleLibraryDetail(
                "client-vip", "Client VIP", "Polite",
                detail.curated(), detail.metrics(), detail.pragmatics(), detail.sourceMeta(),
                "manual", List.of(), NOW, NOW);
        when(styleLibraryService.cloneProfile("client-warm", "client-vip", "Client VIP"))
                .thenReturn(cloned);
        mockMvc.perform(post("/admin/api/style-library/client-warm/clone")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"client-vip\",\"name\":\"Client VIP\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.slug").value("client-vip"))
                .andExpect(jsonPath("$.name").value("Client VIP"));
    }

    @Test
    void deleteMaps409WithReferencingScopesAndForceQueryParam() throws Exception {
        List<ScopeReference> refs = List.of(
                new ScopeReference(ScopeType.PRIMARY_PROFILE, "client", ScopeReference.SOURCE_SQLITE_OVERRIDE));
        when(styleLibraryService.delete("client-warm", false))
                .thenThrow(new StyleLibraryConflictException("referenced", refs));
        when(styleLibraryService.delete("client-warm", true))
                .thenReturn(new DeleteResult("client-warm", 1, List.of()));
        when(styleLibraryService.delete("missing", false))
                .thenThrow(new StyleLibraryNotFoundException("not found"));

        mockMvc.perform(delete("/admin/api/style-library/client-warm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("style_library_referenced"))
                .andExpect(jsonPath("$.referencing_scopes[0].scope_type").value("primary_profile"))
                .andExpect(jsonPath("$.referencing_scopes[0].scope_key").value("client"));

        mockMvc.perform(delete("/admin/api/style-library/client-warm?force=true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slug").value("client-warm"))
                .andExpect(jsonPath("$.cleared_override_count").value(1));

        mockMvc.perform(delete("/admin/api/style-library/missing")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("style_library_not_found"));
    }

    @Test
    void extractExportAndImportEndpointsExposeExpectedHeadersPayloadsAndErrors() throws Exception {
        ExtractionPreview preview = new ExtractionPreview(
                new CuratedStyleProfile(List.of("Concise"), List.of(), List.of(), List.of()),
                new StyleMetrics(1.0, 12.0, 0.5, 0.1, 0.0, 0.0, 0.0),
                null,
                JSON_MAPPER.createObjectNode().put("source_chat_count", 1),
                "openai/gpt-curator",
                List.of(new RedactionHighlight("c1_s1", 1L, 3, 9, 3, 7, "Alex", "[Name]")),
                List.of());
        when(extractorService.extractPreview(any())).thenReturn(preview);

        mockMvc.perform(post("/admin/api/style-library/extract")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source_chat_ids\":[101],\"lookback_days\":90}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.curated.pragmatic_notes[0]").value("Concise"))
                .andExpect(jsonPath("$.redactions[0].original_text").value("Alex"))
                .andExpect(jsonPath("$.redactions[0].replacement").value("[Name]"));

        when(extractorService.extractPreview(any()))
                .thenThrow(new StyleExtractionException("style_curator_unconfigured", "model unset"));
        mockMvc.perform(post("/admin/api/style-library/extract")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source_chat_ids\":[101]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("style_curator_unconfigured"));

        ExportBundle bundle = new ExportBundle(
                1,
                NOW,
                new ExportedStyleProfile(
                        "client-warm",
                        "Client Warm",
                        "Desc",
                        null,
                        new CuratedStyleProfile(List.of("Warm"), List.of(), List.of(), List.of()),
                        new ExportPragmatics(null, List.of(), List.of())));
        when(transferService.exportBundle("client-warm", false)).thenReturn(bundle);

        mockMvc.perform(get("/admin/api/style-library/client-warm/export")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE))
                .andExpect(header().string(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"client-warm.envoy-style.json\""))
                .andExpect(jsonPath("$.schema_version").value(1))
                .andExpect(jsonPath("$.style_profile.slug").value("client-warm"));

        ImportResult dryRunResult = new ImportResult(
                true, false, 1, "client-warm", "client-warm", true, false,
                List.of("Sticker 'stk-x' was not found"),
                new StyleLibraryDetail(
                        "client-warm", "Client Warm", "Desc",
                        new CuratedStyleProfile(List.of("Warm"), List.of(), List.of(), List.of()),
                        null, null, null, null, List.of(), NOW, NOW));
        when(transferService.importBundle(any(), eq(true), eq("custom-slug"), eq(true)))
                .thenReturn(dryRunResult);

        mockMvc.perform(post("/admin/api/style-library/import?dry_run=true&target_slug=custom-slug&overwrite=true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"schema_version\":1,\"style_profile\":{\"slug\":\"client-warm\",\"name\":\"Client Warm\",\"curated\":{\"pragmatic_notes\":[],\"excerpts\":[]}}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dry_run").value(true))
                .andExpect(jsonPath("$.collision").value(true))
                .andExpect(jsonPath("$.warnings[0]").value("Sticker 'stk-x' was not found"));

        when(transferService.importBundle(any(), eq(false), eq(null), eq(null)))
                .thenThrow(new IllegalArgumentException("Unsupported schema_version"));
        mockMvc.perform(post("/admin/api/style-library/import")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"schema_version\":99}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Unsupported schema_version"));

        verify(transferService).exportBundle("client-warm", false);
        verify(transferService).importBundle(any(), anyBoolean(), eq("custom-slug"), eq(true));
    }
}
