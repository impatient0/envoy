package com.impatient0.envoy.webhook;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.WebhookSignatureVerifier.VerificationResult;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class HermesWebhookClientWireMockTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant FIXED_NOW = Instant.parse("2026-11-28T10:15:30Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
    private static final String SECRET = "hermes-super-secret-value";

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @Test
    void redactsSecretInPropertiesToStringAndFailsClosedWhenUrlSetWithoutSecret() {
        HermesWebhookProperties props = new HermesWebhookProperties(
                "http://127.0.0.1:8644/webhooks/envoy",
                SECRET,
                Duration.ofSeconds(3),
                Duration.ofSeconds(10),
                3,
                Duration.ofSeconds(1));
        assertThat(props.toString()).doesNotContain(SECRET).contains("[REDACTED]");

        HermesWebhookProperties missingSecret = new HermesWebhookProperties(
                "http://127.0.0.1:8644/webhooks/envoy",
                "   ",
                Duration.ofSeconds(3),
                Duration.ofSeconds(10),
                3,
                Duration.ofSeconds(1));
        assertThatThrownBy(() -> StateWebhookFixtures.hermesWebhookClient(
                        missingSecret, HttpClient.newHttpClient(), JSON_MAPPER, FIXED_CLOCK))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("webhook-secret");
    }

    @Test
    void skipsDeliveryCleanlyWhenWebhookUrlIsBlank() {
        HermesWebhookProperties blankUrl = new HermesWebhookProperties(
                "  ", "", Duration.ofSeconds(3), Duration.ofSeconds(10), 3, Duration.ofSeconds(1));
        HermesWebhookClient client = StateWebhookFixtures.hermesWebhookClient(
                blankUrl, HttpClient.newHttpClient(), JSON_MAPPER, FIXED_CLOCK);

        boolean delivered = client.emit(HermesWebhookEvent.EscalationEvent.of(
                FIXED_NOW,
                1001L,
                "Alice",
                "client",
                "silent",
                "financial_commitment",
                "Needs wire approval",
                null,
                1,
                true,
                null,
                null));

        assertThat(delivered).isFalse();
        assertThat(wireMock.getAllServeEvents()).isEmpty();
    }

    @Test
    void signsV2PayloadWithHttp11ForEscalationAndShadowDraftEvents() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withStatus(202).withBody("{\"status\":\"accepted\"}")));

        HermesWebhookProperties props = new HermesWebhookProperties(
                wireMock.baseUrl() + "/webhooks/envoy",
                SECRET,
                Duration.ofSeconds(3),
                Duration.ofSeconds(10),
                3,
                Duration.ofMillis(10));
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(props.connectTimeout())
                .build();
        HermesWebhookClient client = StateWebhookFixtures.hermesWebhookClient(
                props, httpClient, JSON_MAPPER, FIXED_CLOCK);

        HermesWebhookEvent.EscalationEvent escalation = HermesWebhookEvent.EscalationEvent.of(
                FIXED_NOW,
                42001L,
                "Alice",
                "client",
                "soft_stall",
                "large_video",
                "Peer sent a 120MB video",
                "Give me a moment to download that on Wi-Fi",
                0,
                true,
                "sent",
                new HermesWebhookEvent.MediaThumbnail("image/jpeg", "AQID"));

        assertThat(client.emit(escalation)).isTrue();

        HermesWebhookEvent.ShadowDraftEvent shadowDraft = HermesWebhookEvent.ShadowDraftEvent.of(
                FIXED_NOW,
                "draft-abc123",
                42002L,
                "Bob",
                "shadow",
                List.of("Got it", "Will check tonight"),
                "Hold until evening",
                991L);

        assertThat(client.emit(shadowDraft)).isTrue();

        wireMock.verify(2, postRequestedFor(urlEqualTo("/webhooks/envoy")));
        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/webhooks/envoy")));
        assertThat(requests).hasSize(2);

        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(
                StateWebhookFixtures.webhookProperties(SECRET, Duration.ofSeconds(300)), FIXED_CLOCK);

        for (LoggedRequest req : requests) {
            // Pinned cleartext http:// must use HTTP/1.1 without h2c Upgrade headers.
            assertThat(req.getHeader("Upgrade")).isNull();
            assertThat(req.getHeader("HTTP2-Settings")).isNull();
            String ts = req.getHeader(WebhookSignatureVerifier.TIMESTAMP_HEADER);
            String sig = req.getHeader(WebhookSignatureVerifier.SIGNATURE_V2_HEADER);
            assertThat(ts).isEqualTo(String.valueOf(FIXED_NOW.getEpochSecond()));
            byte[] rawBody = req.getBodyAsString().getBytes(StandardCharsets.UTF_8);
            assertThat(verifier.verify(ts, sig, rawBody)).isEqualTo(VerificationResult.VALID);
        }

        JsonNode escJson = JSON_MAPPER.readTree(requests.get(0).getBodyAsString());
        assertThat(escJson.get("event").asString()).isEqualTo("escalation");
        assertThat(escJson.get("timestamp").asString()).isEqualTo("2026-11-28T10:15:30Z");
        assertThat(escJson.get("chat_id").asLong()).isEqualTo(42001L);
        assertThat(escJson.get("display_name").asString()).isEqualTo("Alice");
        assertThat(escJson.get("policy_profile").asString()).isEqualTo("client");
        assertThat(escJson.get("mode").asString()).isEqualTo("soft_stall");
        assertThat(escJson.get("reason").asString()).isEqualTo("large_video");
        assertThat(escJson.get("summary").asString()).isEqualTo("Peer sent a 120MB video");
        assertThat(escJson.get("suggested_reply").asString()).isEqualTo("Give me a moment to download that on Wi-Fi");
        assertThat(escJson.get("unread_count").asInt()).isEqualTo(0);
        assertThat(escJson.get("autonomy_paused").asBoolean()).isTrue();
        assertThat(escJson.get("soft_stall_status").asString()).isEqualTo("sent");
        assertThat(escJson.get("media_thumbnail").get("mime_type").asString()).isEqualTo("image/jpeg");
        assertThat(escJson.get("media_thumbnail").get("base64").asString()).isEqualTo("AQID");

        JsonNode draftJson = JSON_MAPPER.readTree(requests.get(1).getBodyAsString());
        assertThat(draftJson.get("event").asString()).isEqualTo("shadow_draft");
        assertThat(draftJson.get("draft_id").asString()).isEqualTo("draft-abc123");
        assertThat(draftJson.get("chat_id").asLong()).isEqualTo(42002L);
        assertThat(draftJson.get("display_name").asString()).isEqualTo("Bob");
        assertThat(draftJson.get("policy_profile").asString()).isEqualTo("shadow");
        assertThat(draftJson.get("bubbles")).hasSize(2);
        assertThat(draftJson.get("notes").asString()).isEqualTo("Hold until evening");
        assertThat(draftJson.get("trigger_msg_id").asLong()).isEqualTo(991L);
    }

    @Test
    void retriesTransient5xxWithExponentialBackoffAndSucceeds() {
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .inScenario("retry-5xx")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("attempt-2")
                .willReturn(aResponse().withStatus(503).withBody("unavailable")));
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .inScenario("retry-5xx")
                .whenScenarioStateIs("attempt-2")
                .willSetStateTo("attempt-3")
                .willReturn(aResponse().withStatus(502).withBody("bad gateway")));
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .inScenario("retry-5xx")
                .whenScenarioStateIs("attempt-3")
                .willReturn(aResponse().withStatus(200).withBody("ok")));

        List<Long> recordedSleepsMs = new ArrayList<>();
        HermesWebhookProperties props = new HermesWebhookProperties(
                wireMock.baseUrl() + "/webhooks/envoy",
                SECRET,
                Duration.ofSeconds(3),
                Duration.ofSeconds(10),
                3,
                Duration.ofSeconds(1));
        HermesWebhookClient client = new HermesWebhookClient(
                props, HttpClient.newHttpClient(), JSON_MAPPER, FIXED_CLOCK, recordedSleepsMs::add);

        boolean delivered = client.emit(HermesWebhookEvent.EscalationEvent.of(
                FIXED_NOW, 1L, "Alice", "friend", "silent", "conflict", "summary", null, 1, true, null, null));

        assertThat(delivered).isTrue();
        assertThat(recordedSleepsMs).containsExactly(1000L, 2000L);
        wireMock.verify(3, postRequestedFor(urlEqualTo("/webhooks/envoy")));
    }

    @Test
    void retriesTransportFaultUpToMaxAttemptsAndReturnsFalseWhenExhausted() {
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        List<Long> recordedSleepsMs = new ArrayList<>();
        HermesWebhookProperties props = new HermesWebhookProperties(
                wireMock.baseUrl() + "/webhooks/envoy",
                SECRET,
                Duration.ofSeconds(3),
                Duration.ofSeconds(10),
                3,
                Duration.ofSeconds(1));
        HermesWebhookClient client = new HermesWebhookClient(
                props, HttpClient.newHttpClient(), JSON_MAPPER, FIXED_CLOCK, recordedSleepsMs::add);

        boolean delivered = client.emit(HermesWebhookEvent.EscalationEvent.of(
                FIXED_NOW, 1L, "Alice", "friend", "silent", "conflict", "summary", null, 1, true, null, null));

        assertThat(delivered).isFalse();
        assertThat(recordedSleepsMs).containsExactly(1000L, 2000L);
        wireMock.verify(3, postRequestedFor(urlEqualTo("/webhooks/envoy")));
    }

    @Test
    void neverRetries4xxResponses() {
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withStatus(401).withBody("invalid signature")));

        List<Long> recordedSleepsMs = new ArrayList<>();
        HermesWebhookProperties props = new HermesWebhookProperties(
                wireMock.baseUrl() + "/webhooks/envoy",
                SECRET,
                Duration.ofSeconds(3),
                Duration.ofSeconds(10),
                3,
                Duration.ofSeconds(1));
        HermesWebhookClient client = new HermesWebhookClient(
                props, HttpClient.newHttpClient(), JSON_MAPPER, FIXED_CLOCK, recordedSleepsMs::add);

        boolean delivered = client.emit(HermesWebhookEvent.EscalationEvent.of(
                FIXED_NOW, 1L, "Alice", "friend", "silent", "conflict", "summary", null, 1, true, null, null));

        assertThat(delivered).isFalse();
        assertThat(recordedSleepsMs).isEmpty();
        wireMock.verify(1, postRequestedFor(urlEqualTo("/webhooks/envoy")));
    }

    @Test
    void noopSinkRejectsNullAndReturnsFalseAndClientImplementsHermesEventSink() {
        HermesEventSink noop = HermesEventSink.noop();
        HermesWebhookEvent.EscalationEvent event = HermesWebhookEvent.EscalationEvent.of(
                FIXED_NOW, 1L, "Alice", "friend", "silent", "conflict", "summary", null, 1, true, null, null);

        assertThat(noop.emit(event)).isFalse();
        assertThatThrownBy(() -> noop.emit(null)).isInstanceOf(NullPointerException.class);

        HermesWebhookProperties blankUrl = new HermesWebhookProperties(
                "  ", "", Duration.ofSeconds(3), Duration.ofSeconds(10), 1, Duration.ZERO);
        HermesWebhookClient client = StateWebhookFixtures.hermesWebhookClient(
                blankUrl, HttpClient.newHttpClient(), JSON_MAPPER, FIXED_CLOCK);
        assertThat(client).isInstanceOf(HermesEventSink.class);
        HermesEventSink asSink = client;
        assertThat(asSink.emit(event)).isFalse();
    }
}
