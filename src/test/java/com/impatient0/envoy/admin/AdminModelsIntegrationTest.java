package com.impatient0.envoy.admin;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.ModelCatalogProperties;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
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

// Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
// WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminModelsIntegrationTest {

    private static final String ADMIN_TOKEN = "models-it-secret";

    @TempDir
    static Path tempDir;

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("models-it.db").toAbsolutePath());
        registry.add("envoy.admin.token", () -> ADMIN_TOKEN);
        registry.add("envoy.scheduler.enabled", () -> "false");
        registry.add("envoy.missions.deadline-sweep-enabled", () -> "false");

        registry.add("envoy.llm.providers.openrouter.base-url", () -> wireMock.baseUrl() + "/openrouter/v1");
        registry.add("envoy.llm.providers.anthropic.base-url", () -> wireMock.baseUrl() + "/anthropic");
        registry.add("envoy.llm.providers.anthropic.api-key", () -> "an-test-key");
        registry.add("envoy.llm.providers.google.base-url", () -> wireMock.baseUrl() + "/google/v1beta/openai");
        registry.add("envoy.llm.providers.google.api-key", () -> "gg-test-key");
        registry.add("envoy.llm.providers.moonshot.base-url", () -> wireMock.baseUrl() + "/moonshot/v1");
        registry.add("envoy.llm.providers.moonshot.api-key", () -> "ms-test-key");
        registry.add("envoy.llm.providers.aitunnel.base-url", () -> wireMock.baseUrl() + "/aitunnel/v1");
        registry.add("envoy.llm.providers.aitunnel.api-key", () -> "at-test-key");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ModelCatalogProperties catalogProperties;

    @Test
    void bootsWithZeroStartupCallsAndServesFullCatalogAcrossAllFivePresets() throws Exception {
        assertThat(catalogProperties.refreshTtl()).isEqualTo(Duration.ofHours(24));
        assertThat(catalogProperties.fetchTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(catalogProperties.maxPages()).isEqualTo(10);
        assertThat(wireMock.getAllServeEvents()).isEmpty();

        wireMock.stubFor(WireMock.get(urlEqualTo("/openrouter/v1/models"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [
                                    {
                                      "id": "google/gemini-3-flash-preview",
                                      "name": "Google: Gemini 3 Flash Preview",
                                      "context_length": 1048576,
                                      "architecture": {
                                        "input_modalities": ["text", "image", "audio"],
                                        "output_modalities": ["text"]
                                      },
                                      "pricing": { "prompt": "0.00000015", "completion": "0.00000060" }
                                    },
                                    {
                                      "id": "moonshotai/kimi-k3.1-pro",
                                      "name": "MoonshotAI: Kimi K3.1 Pro",
                                      "context_length": 128000,
                                      "architecture": {
                                        "input_modalities": ["text", "image"],
                                        "output_modalities": ["text"]
                                      }
                                    }
                                  ]
                                }
                                """)));
        wireMock.stubFor(WireMock.get(urlEqualTo("/anthropic/v1/models?limit=1000"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [{ "id": "claude-sonnet-4-5", "display_name": "Claude Sonnet 4.5" }],
                                  "has_more": false
                                }
                                """)));
        wireMock.stubFor(WireMock.get(urlEqualTo("/google/v1beta/models?pageSize=1000"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "models": [{
                                    "name": "models/gemini-2.5-flash",
                                    "displayName": "Gemini 2.5 Flash",
                                    "inputTokenLimit": 1048576,
                                    "supportedGenerationMethods": ["generateContent"]
                                  }]
                                }
                                """)));
        wireMock.stubFor(WireMock.get(urlEqualTo("/moonshot/v1/models"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                { "data": [{ "id": "kimi-k2-0711-preview" }] }
                                """)));
        wireMock.stubFor(WireMock.get(urlEqualTo("/aitunnel/v1/models"))
                .willReturn(aResponse().withStatus(503).withBody("aitunnel maintenance")));

        // First GET populates cold cache synchronously within bounded wait and isolates aitunnel 503
        mockMvc.perform(get("/admin/api/models")
                        .param("capability", "audio")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.default_provider").value("openrouter"))
                .andExpect(jsonPath("$.refreshing").value(false))
                .andExpect(jsonPath("$.providers.length()").value(5))
                .andExpect(jsonPath("$.providers[?(@.provider=='aitunnel')].status").value(hasItem("error")))
                .andExpect(jsonPath("$.models[*].policy_value").value(hasItem("google/gemini-3-flash-preview")))
                // Both unsupported (Anthropic text+image) and unverified unknown-modality models are excluded under capability=audio
                .andExpect(jsonPath("$.models[*].policy_value").value(not(hasItem("anthropic:claude-sonnet-4-5"))))
                .andExpect(jsonPath("$.models[*].policy_value").value(not(hasItem("google:gemini-2.5-flash"))))
                .andExpect(jsonPath("$.models[*].policy_value").value(not(hasItem("moonshot:kimi-k2-0711-preview"))));

        // Omitting capability ("Show all") returns unknown-modality models as well
        mockMvc.perform(get("/admin/api/models")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.models[*].policy_value").value(hasItem("google:gemini-2.5-flash")))
                .andExpect(jsonPath("$.models[*].policy_value").value(hasItem("moonshot:kimi-k2-0711-preview")));

        // Fix aitunnel and refresh single provider
        wireMock.stubFor(WireMock.get(urlEqualTo("/aitunnel/v1/models"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                { "data": [{ "id": "gpt-5", "name": "GPT-5" }] }
                                """)));

        mockMvc.perform(post("/admin/api/models/refresh")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"provider\":\"aitunnel\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providers[?(@.provider=='aitunnel')].status").value(hasItem("ok")))
                .andExpect(jsonPath("$.providers[?(@.provider=='aitunnel')].model_count").value(hasItem(1)));

        mockMvc.perform(get("/admin/api/models")
                        .param("provider", "aitunnel")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.models[0].policy_value").value("aitunnel:gpt-5"));

        // Verify openrouter was NOT refetched during single-provider refresh for aitunnel
        wireMock.verify(1, getRequestedFor(urlEqualTo("/openrouter/v1/models")));
    }
}
