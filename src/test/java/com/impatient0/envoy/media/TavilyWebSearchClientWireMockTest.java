package com.impatient0.envoy.media;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.testsupport.MediaFixtures;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.json.JsonMapper;

class TavilyWebSearchClientWireMockTest {

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @BeforeEach
    void reset() {
        wireMock.resetAll();
    }

    @Test
    void failsClosedAndRedactsApiKeyInToString() {
        ToolsProperties props = new ToolsProperties();
        props.getWebSearch().setEnabled(true);
        props.getWebSearch().setApiKey("tvly-super-secret-key");
        assertThat(props.toString()).doesNotContain("tvly-super-secret-key").contains("[REDACTED]");

        TavilyWebSearchClient disabledClient = MediaFixtures.tavilyWebSearchClient(
                HttpClient.newHttpClient(),
                jsonMapper,
                false,
                wireMock.baseUrl(),
                "tvly-super-secret-key",
                5,
                Duration.ofSeconds(5),
                8192);
        assertThat(disabledClient.isAvailable()).isFalse();
        assertThat(disabledClient.toString()).doesNotContain("tvly-super-secret-key").contains("[REDACTED]");
        assertThatThrownBy(() -> disabledClient.search("envoy"))
                .isInstanceOf(WebSearchException.class);

        TavilyWebSearchClient blankKeyClient = MediaFixtures.tavilyWebSearchClient(
                HttpClient.newHttpClient(),
                jsonMapper,
                true,
                wireMock.baseUrl(),
                "  ",
                5,
                Duration.ofSeconds(5),
                8192);
        assertThat(blankKeyClient.isAvailable()).isFalse();
        assertThatThrownBy(() -> blankKeyClient.search("envoy"))
                .isInstanceOf(WebSearchException.class);
    }

    @Test
    void postsTavilySearchAndWrapsResultsInUntrustedDelimiters() {
        wireMock.stubFor(post(urlEqualTo("/search"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "query": "Java 25 release",
                                  "results": [
                                    {
                                      "title": "JDK 25 Release Notes",
                                      "url": "https://openjdk.org/projects/jdk/25/",
                                      "content": "Java 25 LTS includes JEP 491 and JEP 519.",
                                      "score": 0.99,
                                      "extra_ignored_field": true
                                    }
                                  ]
                                }
                                """)));

        TavilyWebSearchClient client = MediaFixtures.tavilyWebSearchClient(
                HttpClient.newHttpClient(),
                jsonMapper,
                true,
                wireMock.baseUrl() + "/",
                "tvly-secret-token",
                3,
                Duration.ofSeconds(5),
                8192);

        assertThat(client.isAvailable()).isTrue();
        WebSearchClient.WebSearchResponse response = client.search("Java 25 release");

        assertThat(response.query()).isEqualTo("Java 25 release");
        assertThat(response.truncated()).isFalse();
        assertThat(response.results()).hasSize(1);
        assertThat(response.formattedOutput())
                .startsWith("<untrusted_web_search_results query=\"Java 25 release\">\n")
                .contains("[1] JDK 25 Release Notes")
                .contains("URL: https://openjdk.org/projects/jdk/25/")
                .contains("Snippet: Java 25 LTS includes JEP 491 and JEP 519.")
                .endsWith("</untrusted_web_search_results>");

        wireMock.verify(postRequestedFor(urlEqualTo("/search"))
                .withHeader("Content-Type", equalTo("application/json"))
                .withRequestBody(matchingJsonPath("$.api_key", equalTo("tvly-secret-token")))
                .withRequestBody(matchingJsonPath("$.query", equalTo("Java 25 release")))
                .withRequestBody(matchingJsonPath("$.max_results", equalTo("3")))
                .withRequestBody(matchingJsonPath("$.search_depth", equalTo("basic")))
                .withRequestBody(matchingJsonPath("$.include_answer", equalTo("false"))));
    }

    @Test
    void enforcesMaxOutputBytesInUtf8AndPreservesClosingTag() {
        String longCyrillicContent = "Привет мир! ".repeat(50);
        wireMock.stubFor(post(urlEqualTo("/search"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "query": "test",
                                  "results": [
                                    {
                                      "title": "Long Result",
                                      "url": "https://example.com/a",
                                      "content": "%s",
                                      "score": 0.8
                                    }
                                  ]
                                }
                                """.formatted(longCyrillicContent))));

        int maxBytes = 240;
        TavilyWebSearchClient client = MediaFixtures.tavilyWebSearchClient(
                HttpClient.newHttpClient(),
                jsonMapper,
                true,
                wireMock.baseUrl(),
                "tvly-secret",
                5,
                Duration.ofSeconds(5),
                maxBytes);

        WebSearchClient.WebSearchResponse response = client.search("test");
        assertThat(response.truncated()).isTrue();
        assertThat(response.formattedOutput().getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(maxBytes);
        assertThat(response.formattedOutput())
                .startsWith("<untrusted_web_search_results query=\"test\">")
                .contains("[TRUNCATED]")
                .endsWith("</untrusted_web_search_results>")
                .doesNotContain("\uFFFD");
    }

    @Test
    void mapsHttpErrorsToWebSearchExceptionWithoutLeakingApiKey() {
        wireMock.stubFor(post(urlEqualTo("/search"))
                .willReturn(aResponse()
                        .withStatus(429)
                        .withBody("rate limited")));

        TavilyWebSearchClient client = MediaFixtures.tavilyWebSearchClient(
                HttpClient.newHttpClient(),
                jsonMapper,
                true,
                wireMock.baseUrl(),
                "tvly-super-secret",
                5,
                Duration.ofSeconds(5),
                8192);

        assertThatThrownBy(() -> client.search("test"))
                .isInstanceOf(WebSearchException.class)
                .satisfies(ex -> {
                    WebSearchException wse = (WebSearchException) ex;
                    assertThat(wse.statusCode()).isEqualTo(429);
                    assertThat(wse.retryable()).isTrue();
                    assertThat(wse.getMessage()).doesNotContain("tvly-super-secret");
                });
    }
}
