package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.HermesWebhookProperties;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class HermesShadowDraftNotifierTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-11-28T14:00:00Z");

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @Test
    void emitsSignedShadowDraftEventWithParsedBubblesAndMetadata() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withStatus(202).withBody("{\"status\":\"accepted\"}")));

        HermesWebhookProperties props = new HermesWebhookProperties(
                wireMock.baseUrl() + "/webhooks/envoy",
                "shadow-secret",
                Duration.ofSeconds(3),
                Duration.ofSeconds(10),
                1,
                Duration.ZERO);
        Clock fixedClock = Clock.fixed(NOW, ZoneOffset.UTC);
        HermesWebhookClient client = StateWebhookFixtures.hermesWebhookClient(
                props, HttpClient.newHttpClient(), JSON_MAPPER, fixedClock);
        HermesShadowDraftNotifier notifier = new HermesShadowDraftNotifier(client, JSON_MAPPER, fixedClock);

        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        ResolvedPolicy shadowPolicy = PolicyResolver.forStaticCatalog(catalog).resolve(88001L, List.of("friend", "shadow"));

        ShadowDraft draft = new ShadowDraft(
                "draft-123456789abc",
                88001L,
                "[\"Hey!\",\"Sounds good for tomorrow\"]",
                "Drafted friendly response",
                "pending",
                554L,
                NOW,
                null);

        notifier.notifyCreated(draft, shadowPolicy, "Alice");

        var requests = wireMock.findAll(postRequestedFor(urlEqualTo("/webhooks/envoy")));
        assertThat(requests).hasSize(1);
        JsonNode json = JSON_MAPPER.readTree(requests.getFirst().getBodyAsString());
        assertThat(json.get("event").asString()).isEqualTo("shadow_draft");
        assertThat(json.get("timestamp").asString()).isEqualTo("2026-11-28T14:00:00Z");
        assertThat(json.get("draft_id").asString()).isEqualTo("draft-123456789abc");
        assertThat(json.get("chat_id").asLong()).isEqualTo(88001L);
        assertThat(json.get("display_name").asString()).isEqualTo("Alice");
        assertThat(json.get("policy_profile").asString()).isEqualTo("friend");
        assertThat(json.get("bubbles")).hasSize(2);
        assertThat(json.get("bubbles").get(0).asString()).isEqualTo("Hey!");
        assertThat(json.get("bubbles").get(1).asString()).isEqualTo("Sounds good for tomorrow");
        assertThat(json.get("notes").asString()).isEqualTo("Drafted friendly response");
        assertThat(json.get("trigger_msg_id").asLong()).isEqualTo(554L);
    }
}
