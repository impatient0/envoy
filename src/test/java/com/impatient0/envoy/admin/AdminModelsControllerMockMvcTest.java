package com.impatient0.envoy.admin;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.llm.ModelCatalogService;
import com.impatient0.envoy.llm.ModelCatalogService.ModelCatalogEntryView;
import com.impatient0.envoy.llm.ModelCatalogService.ModelCatalogProviderStatus;
import com.impatient0.envoy.llm.ModelCatalogService.ModelCatalogResponse;
import com.impatient0.envoy.llm.ModelCatalogService.RefreshModelsResponse;
import com.impatient0.envoy.testsupport.AdminTestFixtures;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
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
        AdminModelsController.class,
        AdminExceptionHandler.class
})
@Import({
        AdminModelsControllerMockMvcTest.MockServicesConfig.class,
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
class AdminModelsControllerMockMvcTest {

    private static final String ADMIN_TOKEN = "test-admin-secret";
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ModelCatalogService modelCatalogService;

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
        ModelCatalogService modelCatalogService() {
            return mock(ModelCatalogService.class);
        }
    }

    @Test
    void enforcesAuthAndCsrfAndSerializesModelsJsonContract() throws Exception {
        mockMvc.perform(get("/admin/api/models"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/admin/api/models/refresh"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(modelCatalogService);

        ModelCatalogResponse response = new ModelCatalogResponse(
                "openrouter",
                false,
                List.of(new ModelCatalogProviderStatus(
                        "openrouter", "openrouter", true, "ok", 312, NOW, null)),
                List.of(new ModelCatalogEntryView(
                        "google/gemini-3-flash-preview",
                        "openrouter",
                        "google/gemini-3-flash-preview",
                        "Google: Gemini 3 Flash Preview",
                        false,
                        1048576,
                        List.of("text", "image", "audio"),
                        List.of("text"),
                        0.15,
                        0.60,
                        "supported")));
        when(modelCatalogService.queryModels("gemini", "audio", "openrouter", 25))
                .thenReturn(response);

        mockMvc.perform(get("/admin/api/models")
                        .param("q", "gemini")
                        .param("capability", "audio")
                        .param("provider", "openrouter")
                        .param("limit", "25")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.default_provider").value("openrouter"))
                .andExpect(jsonPath("$.refreshing").value(false))
                .andExpect(jsonPath("$.providers[0].provider").value("openrouter"))
                .andExpect(jsonPath("$.providers[0].preset").value("openrouter"))
                .andExpect(jsonPath("$.providers[0].configured").value(true))
                .andExpect(jsonPath("$.providers[0].status").value("ok"))
                .andExpect(jsonPath("$.providers[0].model_count").value(312))
                .andExpect(jsonPath("$.providers[0].fetched_at").value("2026-12-14T00:00:00Z"))
                .andExpect(jsonPath("$.providers[0].error").isEmpty())
                .andExpect(jsonPath("$.models[0].policy_value").value("google/gemini-3-flash-preview"))
                .andExpect(jsonPath("$.models[0].provider").value("openrouter"))
                .andExpect(jsonPath("$.models[0].model_id").value("google/gemini-3-flash-preview"))
                .andExpect(jsonPath("$.models[0].display_name").value("Google: Gemini 3 Flash Preview"))
                .andExpect(jsonPath("$.models[0].is_route_alias").value(false))
                .andExpect(jsonPath("$.models[0].context_length").value(1048576))
                .andExpect(jsonPath("$.models[0].input_modalities[0]").value("text"))
                .andExpect(jsonPath("$.models[0].input_modalities[1]").value("image"))
                .andExpect(jsonPath("$.models[0].input_modalities[2]").value("audio"))
                .andExpect(jsonPath("$.models[0].output_modalities[0]").value("text"))
                .andExpect(jsonPath("$.models[0].prompt_price_per_million").value(0.15))
                .andExpect(jsonPath("$.models[0].completion_price_per_million").value(0.60))
                .andExpect(jsonPath("$.models[0].capability_match").value("supported"));

        // Cookie auth + CSRF header enforcement on POST /refresh
        Cookie sessionCookie = loginCookie();
        mockMvc.perform(post("/admin/api/models/refresh")
                        .cookie(sessionCookie))
                .andExpect(status().isForbidden());

        RefreshModelsResponse refreshResp = new RefreshModelsResponse(List.of(
                new ModelCatalogProviderStatus("anthropic", "anthropic", true, "ok", 4, NOW, null)));
        when(modelCatalogService.refresh("anthropic")).thenReturn(refreshResp);
        when(modelCatalogService.refresh(null)).thenReturn(refreshResp);

        mockMvc.perform(post("/admin/api/models/refresh")
                        .cookie(sessionCookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"provider\":\"anthropic\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providers[0].provider").value("anthropic"))
                .andExpect(jsonPath("$.providers[0].model_count").value(4));
        verify(modelCatalogService).refresh("anthropic");

        mockMvc.perform(post("/admin/api/models/refresh")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providers[0].provider").value("anthropic"));
        verify(modelCatalogService).refresh(null);

        when(modelCatalogService.queryModels(null, "invalid", null, null))
                .thenThrow(new IllegalArgumentException("Invalid capability 'invalid'"));
        mockMvc.perform(get("/admin/api/models")
                        .param("capability", "invalid")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Invalid capability 'invalid'"));
    }

    private Cookie loginCookie() throws Exception {
        MvcResult login = mockMvc.perform(post("/admin/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String setCookie = login.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        String cookiePair = setCookie.split(";", 2)[0];
        int eq = cookiePair.indexOf('=');
        return new Cookie(cookiePair.substring(0, eq), cookiePair.substring(eq + 1));
    }
}
