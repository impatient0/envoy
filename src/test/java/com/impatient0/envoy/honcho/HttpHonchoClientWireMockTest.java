package com.impatient0.envoy.honcho;

import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.testsupport.HonchoFixtures;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.json.JsonMapper;

class HttpHonchoClientWireMockTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @Test
    void exercisesAllHonchoV3EndpointsWithBearerAuthAndMutualExclusion() {
        String apiKey = "honcho-secret-key-xyz";
        HttpHonchoClient client = HonchoFixtures.httpHonchoClient(
                HttpClient.newHttpClient(),
                JSON_MAPPER,
                wireMock.baseUrl(),
                apiKey,
                Duration.ofSeconds(5));

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .withRequestBody(matchingJsonPath("$.id", equalTo("envoy")))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"id":"envoy","metadata":{"env":"test"}}
                        """)));

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"id":"tg_101","workspace_id":"envoy","metadata":{}}
                        """)));

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/scopes"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"id":"tg_dm_101","workspace_id":"envoy"}
                        """)));

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/sessions"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .withRequestBody(matchingJsonPath("$.peers.envoy_proxy.observe_me", equalTo("false")))
                .withRequestBody(matchingJsonPath("$.peers.envoy_proxy.observe_others", equalTo("true")))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"id":"tg_dm_101","workspace_id":"envoy","metadata":{}}
                        """)));

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/sessions/tg_dm_101/peers"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"id":"tg_dm_101","workspace_id":"envoy","metadata":{}}
                        """)));

        wireMock.stubFor(put(urlEqualTo("/v3/workspaces/envoy/sessions/tg_dm_101/peers/envoy_proxy/config"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .withRequestBody(matchingJsonPath("$.observe_me", equalTo("false")))
                .willReturn(aResponse().withStatus(204)));

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/scopes/tg_dm_101/sessions"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .withRequestBody(matchingJsonPath("$.session_ids[0]", equalTo("tg_dm_101")))
                .willReturn(aResponse().withStatus(204)));

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/sessions/tg_dm_101/messages"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .willReturn(aResponse().withStatus(201).withBody("""
                        [{"id":"msg-1","content":"hey there","peer_id":"tg_101","session_id":"tg_dm_101","metadata":{"chat_id":101,"msg_id":1},"created_at":"2026-11-28T10:00:00Z"}]
                        """)));

        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_101/card"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"peer_card":["Lives in Berlin","Prefers concise texts"]}
                        """)));

        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_101/context"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"peer_id":"tg_101","target_id":"tg_101","representation":"Works in product","peer_card":["Lives in Berlin"]}
                        """)));

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_101/representation"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .withRequestBody(matchingJsonPath("$.session_id", equalTo("tg_dm_101")))
                .withRequestBody(matchingJsonPath("$[?(!@.scope)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"representation":"Planning Berlin trip next month."}
                        """)));

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_101/chat"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .withRequestBody(matchingJsonPath("$.scope[0]", equalTo("tg_dm_101")))
                .withRequestBody(matchingJsonPath("$.scope[1]", equalTo("work")))
                .withRequestBody(matchingJsonPath("$[?(!@.session_id)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"content":"Alice asked to meet on Friday at 18:00."}
                        """)));

        wireMock.stubFor(delete(urlEqualTo("/v3/workspaces/envoy"))
                .withHeader("Authorization", equalTo("Bearer " + apiKey))
                .willReturn(aResponse().withStatus(204)));

        assertThat(client.getOrCreateWorkspace("envoy", Map.of()).id()).isEqualTo("envoy");
        assertThat(client.getOrCreatePeer("envoy", "tg_101", Map.of()).id()).isEqualTo("tg_101");
        assertThat(client.getOrCreateScope("envoy", "tg_dm_101").id()).isEqualTo("tg_dm_101");

        Map<String, HonchoApiModels.PeerConfig> peers = Map.of(
                "tg_101", new HonchoApiModels.PeerConfig(true, false),
                "owner", new HonchoApiModels.PeerConfig(true, true),
                "envoy_proxy", new HonchoApiModels.PeerConfig(false, true));
        assertThat(client.getOrCreateSession("envoy", "tg_dm_101", peers, List.of("tg_dm_101")).id())
                .isEqualTo("tg_dm_101");
        assertThat(client.addSessionPeers("envoy", "tg_dm_101", peers).id()).isEqualTo("tg_dm_101");
        client.updateSessionPeerConfig("envoy", "tg_dm_101", "envoy_proxy", new HonchoApiModels.PeerConfig(false, true));
        client.addScopeSessions("envoy", "tg_dm_101", List.of("tg_dm_101"));

        List<HonchoApiModels.Message> created = client.addMessages(
                "envoy",
                "tg_dm_101",
                List.of(new HonchoApiModels.MessageInput(
                        "hey there", "tg_101", Map.of("chat_id", 101L, "msg_id", 1L), "2026-11-28T10:00:00Z")));
        assertThat(created).hasSize(1);
        assertThat(created.getFirst().id()).isEqualTo("msg-1");

        HonchoApiModels.PeerCardResponse card = client.getPeerCard("envoy", "tg_101", null);
        assertThat(card.peerCard()).containsExactly("Lives in Berlin", "Prefers concise texts");

        HonchoApiModels.PeerContextResponse ctx = client.getPeerContext("envoy", "tg_101");
        assertThat(ctx.representation()).isEqualTo("Works in product");

        HonchoApiModels.RepresentationResponse rep = client.getPeerRepresentation(
                "envoy", "tg_101", new HonchoApiModels.RepresentationRequest("tg_dm_101", null, null, 25));
        assertThat(rep.representation()).isEqualTo("Planning Berlin trip next month.");

        HonchoApiModels.ChatResponse chat = client.chatWithPeer(
                "envoy",
                "tg_101",
                new HonchoApiModels.ChatRequest("When is Friday meetup?", null, List.of("tg_dm_101", "work"), null, "low", false));
        assertThat(chat.content()).isEqualTo("Alice asked to meet on Friday at 18:00.");

        client.deleteWorkspace("envoy");

        wireMock.verify(putRequestedFor(urlEqualTo("/v3/workspaces/envoy/sessions/tg_dm_101/peers/envoy_proxy/config")));
        wireMock.verify(deleteRequestedFor(urlEqualTo("/v3/workspaces/envoy")));
    }

    @Test
    void omitsAuthorizationHeaderWhenApiKeyBlankAndNeverLeaksSecretInExceptions() {
        HttpHonchoClient client = HonchoFixtures.httpHonchoClient(
                HttpClient.newHttpClient(),
                JSON_MAPPER,
                wireMock.baseUrl(),
                "   ",
                Duration.ofSeconds(5));

        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_101/card"))
                .withHeader("Authorization", absent())
                .willReturn(aResponse().withStatus(404).withBody("{\"detail\":\"Peer not found\"}")));

        assertThatThrownBy(() -> client.getPeerCard("envoy", "tg_101", null))
                .isInstanceOf(HonchoException.class)
                .satisfies(ex -> {
                    HonchoException h = (HonchoException) ex;
                    assertThat(h.statusCode()).isEqualTo(404);
                    assertThat(h.isNotFound()).isTrue();
                    assertThat(h.retryable()).isFalse();
                });

        String secret = "super-secret-api-key-999";
        HttpHonchoClient secretClient = HonchoFixtures.httpHonchoClient(
                HttpClient.newHttpClient(),
                JSON_MAPPER,
                wireMock.baseUrl(),
                secret,
                Duration.ofSeconds(5));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces"))
                .willReturn(aResponse().withStatus(503).withBody("upstream busy")));

        assertThatThrownBy(() -> secretClient.getOrCreateWorkspace("envoy", Map.of()))
                .isInstanceOf(HonchoException.class)
                .satisfies(ex -> {
                    HonchoException h = (HonchoException) ex;
                    assertThat(h.statusCode()).isEqualTo(503);
                    assertThat(h.retryable()).isTrue();
                    assertThat(h.getMessage()).doesNotContain(secret);
                });

        wireMock.verify(postRequestedFor(urlEqualTo("/v3/workspaces"))
                .withHeader("Authorization", equalTo("Bearer " + secret)));
    }

    @Test
    void enforcesMutuallyExclusiveScopeAndBatchLimitsClientSide() {
        assertThatThrownBy(() -> new HonchoApiModels.RepresentationRequest("tg_dm_1", List.of("work"), null, 25))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HonchoApiModels.ChatRequest("hi", "tg_dm_1", List.of("work"), null, "low", false))
                .isInstanceOf(IllegalArgumentException.class);

        HttpHonchoClient client = HonchoFixtures.httpHonchoClient(
                HttpClient.newHttpClient(), JSON_MAPPER, wireMock.baseUrl(), null, Duration.ofSeconds(5));

        List<HonchoApiModels.MessageInput> oversizedBatch = java.util.stream.IntStream.range(0, 101)
                .mapToObj(i -> new HonchoApiModels.MessageInput("msg " + i, "tg_1", null, null))
                .toList();
        assertThatThrownBy(() -> client.addMessages("envoy", "tg_dm_1", oversizedBatch))
                .isInstanceOf(IllegalArgumentException.class);

        String tooLong = "a".repeat(25_001);
        assertThatThrownBy(() -> client.addMessages(
                "envoy", "tg_dm_1", List.of(new HonchoApiModels.MessageInput(tooLong, "tg_1", null, null))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void appendsUrlEncodedTargetQueryParamOnlyWhenTargetPeerIdIsNonBlank() {
        HttpHonchoClient client = HonchoFixtures.httpHonchoClient(
                HttpClient.newHttpClient(), JSON_MAPPER, wireMock.baseUrl(), null, Duration.ofSeconds(5));

        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_101/card"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"peer_card":["Self fact"]}
                        """)));
        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_101/card?target=owner%20peer"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"peer_card":["Owner fact shared in chat"]}
                        """)));

        assertThat(client.getPeerCard("envoy", "tg_101", null).peerCard()).containsExactly("Self fact");
        assertThat(client.getPeerCard("envoy", "tg_101", "   ").peerCard()).containsExactly("Self fact");
        assertThat(client.getPeerCard("envoy", "tg_101", " owner peer ").peerCard())
                .containsExactly("Owner fact shared in chat");

        wireMock.verify(2, getRequestedFor(urlEqualTo("/v3/workspaces/envoy/peers/tg_101/card")));
        wireMock.verify(1, getRequestedFor(urlEqualTo("/v3/workspaces/envoy/peers/tg_101/card?target=owner%20peer")));
    }
}
