package com.impatient0.envoy.mcp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.extension.ResponseTransformerV2;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import java.lang.reflect.RecordComponent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class PacingHistoryClientTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final String RO_TOKEN = "ro-pacing-secret-token";

    @RegisterExtension
    WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig()
                    .dynamicPort()
                    .extensions(new JsonRpcIdTransformer()))
            .build();

    static final class JsonRpcIdTransformer implements ResponseTransformerV2 {
        @Override
        public String getName() {
            return "jsonrpc-id";
        }

        @Override
        public Response transform(Response response, ServeEvent serveEvent) {
            if (response.getStatus() != 200 || response.getBody() == null || response.getBody().length == 0) {
                return response;
            }
            try {
                JsonNode reqNode = JSON_MAPPER.readTree(serveEvent.getRequest().getBodyAsString());
                JsonNode resNode = JSON_MAPPER.readTree(response.getBodyAsString());
                if (reqNode.has("id") && resNode instanceof ObjectNode obj) {
                    obj.set("id", reqNode.get("id"));
                    return Response.Builder.like(response)
                            .but()
                            .body(JSON_MAPPER.writeValueAsString(obj))
                            .build();
                }
            } catch (Exception ignored) {
                // Non-JSON responses pass through untouched.
            }
            return response;
        }
    }

    private TgCadenceMcpProperties properties() {
        return new TgCadenceMcpProperties(
                wireMock.baseUrl(), "control-token", RO_TOKEN, Duration.ofSeconds(5), Duration.ofSeconds(5));
    }

    private void stubInitializeLifecycle(String sessionId) {
        String authHeader = "Bearer " + RO_TOKEN;
        wireMock.stubFor(post(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo(authHeader))
                .withRequestBody(matchingJsonPath("$.method", equalTo("initialize")))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withHeader("Mcp-Session-Id", sessionId)
                        .withBody("""
                                {
                                  "jsonrpc": "2.0",
                                  "result": {
                                    "protocolVersion": "2025-11-25",
                                    "capabilities": { "tools": {} },
                                    "serverInfo": { "name": "tg-cadence", "version": "0.1.0" }
                                  }
                                }
                                """)));

        wireMock.stubFor(post(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo(authHeader))
                .withRequestBody(matchingJsonPath("$.method", equalTo("notifications/initialized")))
                .willReturn(aResponse().withStatus(202)));

        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo(authHeader))
                .willReturn(aResponse().withStatus(405)));

        wireMock.stubFor(delete(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo(authHeader))
                .willReturn(aResponse().withStatus(200)));
    }

    private void stubPacingHistorySuccess(String sessionId, String structuredJson) {
        String authHeader = "Bearer " + RO_TOKEN;
        String body = """
                {
                  "jsonrpc": "2.0",
                  "result": {
                    "content": [{ "type": "text", "text": %s }],
                    "structuredContent": %s,
                    "isError": false
                  }
                }
                """.formatted(JSON_MAPPER.writeValueAsString(structuredJson), structuredJson);

        wireMock.stubFor(post(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo(authHeader))
                .withHeader("Mcp-Session-Id", equalTo(sessionId))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_pacing_history")))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    private void stubSessionNotFound(String sessionId) {
        wireMock.stubFor(post(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + RO_TOKEN))
                .withHeader("Mcp-Session-Id", equalTo(sessionId))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_pacing_history")))
                .willReturn(aResponse()
                        .withStatus(404)
                        .withHeader("Content-Type", "text/plain")
                        .withBody("Session not found")));
    }

    @Test
    void validatesQueryBoundsMatchingCadenceProtocolV14() {
        List<Long> maxChatIds = LongStream.rangeClosed(1, 100).boxed().toList();
        List<Long> tooManyChatIds = LongStream.rangeClosed(1, 101).boxed().toList();

        PacingHistoryQuery boundaryValid = new PacingHistoryQuery(maxChatIds, 0L, 0L, 1, 1, 1);
        assertThat(boundaryValid.chatIds()).hasSize(100);

        PacingHistoryQuery upperBoundaryValid = new PacingHistoryQuery(
                List.of(101L), 100L, 200L, 100, 2000, 25000);
        assertThat(upperBoundaryValid.maxTotalMessages()).isEqualTo(25000);

        // Non-positive or null chat_ids entries
        assertThatThrownBy(() -> new PacingHistoryQuery(List.of(0L), null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PacingHistoryQuery(List.of(-42L), null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PacingHistoryQuery(Arrays.asList(101L, null), null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);

        // chat_ids size > 100
        assertThatThrownBy(() -> new PacingHistoryQuery(tooManyChatIds, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);

        // Negative since/until and until < since
        assertThatThrownBy(() -> new PacingHistoryQuery(null, -1L, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PacingHistoryQuery(null, null, -1L, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PacingHistoryQuery(null, 500L, 499L, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);

        // Limit bounds
        assertThatThrownBy(() -> new PacingHistoryQuery(null, null, null, 0, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PacingHistoryQuery(null, null, null, 101, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PacingHistoryQuery(null, null, null, null, 0, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PacingHistoryQuery(null, null, null, null, 2001, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PacingHistoryQuery(null, null, null, null, null, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PacingHistoryQuery(null, null, null, null, null, 25001))
                .isInstanceOf(IllegalArgumentException.class);

        // Defensive copy of mutable list
        List<Long> mutable = new ArrayList<>(List.of(10L, 20L));
        PacingHistoryQuery copied = new PacingHistoryQuery(mutable, 10L, 20L, null, 500, 1000);
        mutable.add(30L);
        assertThat(copied.chatIds()).containsExactly(10L, 20L);
    }

    @Test
    void deserializesResponseIgnoringUnknownFieldsAndExposingZeroPlaintextFields() {
        assertThat(PacingHistoryResponse.PacingMessage.class.getRecordComponents())
                .extracting(RecordComponent::getName)
                .containsExactly(
                        "msgId",
                        "isOutgoing",
                        "origin",
                        "timestamp",
                        "charLen",
                        "endsWithQuestion",
                        "mediaType",
                        "mediaDurationSec");

        String json = """
                {
                  "since": 1788199200,
                  "until": 1795975200,
                  "truncated": true,
                  "future_top_field": "ignored",
                  "chats": [
                    {
                      "chat_id": 1001,
                      "display_name": "Alex",
                      "total_messages_in_window": 42,
                      "truncated": true,
                      "future_chat_field": 123,
                      "messages": [
                        {
                          "msg_id": 400,
                          "is_outgoing": false,
                          "origin": "peer",
                          "timestamp": 1795974000,
                          "char_len": 25,
                          "ends_with_question": true,
                          "media_type": "voice",
                          "media_duration_sec": 74.5,
                          "unexpected_plaintext_probe": "must be ignored"
                        },
                        {
                          "msg_id": 401,
                          "is_outgoing": true,
                          "origin": "daemon",
                          "timestamp": 1795974018,
                          "char_len": 14,
                          "ends_with_question": false
                        }
                      ]
                    }
                  ]
                }
                """;

        JsonMapper strictMapper = JsonMapper.builder()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
        PacingHistoryResponse parsed = strictMapper.readValue(json, PacingHistoryResponse.class);

        assertThat(parsed.since()).isEqualTo(1_788_199_200L);
        assertThat(parsed.until()).isEqualTo(1_795_975_200L);
        assertThat(parsed.truncated()).isTrue();
        assertThat(parsed.chats()).hasSize(1);

        PacingHistoryResponse.ChatPacingHistory chat = parsed.chats().getFirst();
        assertThat(chat.chatId()).isEqualTo(1001L);
        assertThat(chat.displayName()).isEqualTo("Alex");
        assertThat(chat.totalMessagesInWindow()).isEqualTo(42);
        assertThat(chat.truncated()).isTrue();
        assertThat(chat.messages()).containsExactly(
                new PacingHistoryResponse.PacingMessage(400L, false, "peer", 1_795_974_000L, 25, true, "voice", 74.5),
                new PacingHistoryResponse.PacingMessage(401L, true, "daemon", 1_795_974_018L, 14, false, null, null));

        PacingHistoryResponse nullLists = new PacingHistoryResponse(null, null, false, null);
        assertThat(nullLists.chats()).isEmpty();
        PacingHistoryResponse.ChatPacingHistory nullMsgs =
                new PacingHistoryResponse.ChatPacingHistory(1L, "X", 0, false, null);
        assertThat(nullMsgs.messages()).isEmpty();
    }

    @Test
    void serializesNonNullArgumentsAndOmitsNullsOverRoSurface() {
        stubInitializeLifecycle("sess-ro-pacing-1");
        stubPacingHistorySuccess("sess-ro-pacing-1", """
                {
                  "since": 1788199200,
                  "until": null,
                  "truncated": false,
                  "chats": [
                    {
                      "chat_id": 1001,
                      "display_name": "Alex",
                      "total_messages_in_window": 2,
                      "truncated": false,
                      "messages": [
                        {
                          "msg_id": 400,
                          "is_outgoing": false,
                          "origin": "peer",
                          "timestamp": 1795974000,
                          "char_len": 25,
                          "ends_with_question": true
                        },
                        {
                          "msg_id": 401,
                          "is_outgoing": true,
                          "origin": "human",
                          "timestamp": 1795974018,
                          "char_len": 14,
                          "ends_with_question": false
                        }
                      ]
                    }
                  ]
                }
                """);

        try (TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(properties(), JSON_MAPPER)) {
            PacingHistoryResponse defaultResponse = ro.getPacingHistory(PacingHistoryQuery.defaults());
            assertThat(defaultResponse.since()).isEqualTo(1_788_199_200L);
            assertThat(defaultResponse.until()).isNull();
            assertThat(defaultResponse.truncated()).isFalse();
            assertThat(defaultResponse.chats()).hasSize(1);
            assertThat(defaultResponse.chats().getFirst().messages()).hasSize(2);

            PacingHistoryQuery fullQuery = new PacingHistoryQuery(
                    List.of(1001L, 1002L), 1_788_199_200L, 1_795_975_000L, 10, 500, 5000);
            PacingHistoryResponse filtered = ro.getPacingHistory(fullQuery);
            assertThat(filtered.chats()).hasSize(1);
        }

        // Default query omitted all null arguments.
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + RO_TOKEN))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_pacing_history")))
                .withRequestBody(matchingJsonPath("$.params.arguments[?(!@.chat_ids)]"))
                .withRequestBody(matchingJsonPath("$.params.arguments[?(!@.since)]"))
                .withRequestBody(matchingJsonPath("$.params.arguments[?(!@.until)]"))
                .withRequestBody(matchingJsonPath("$.params.arguments[?(!@.max_chats)]"))
                .withRequestBody(matchingJsonPath("$.params.arguments[?(!@.max_messages_per_chat)]"))
                .withRequestBody(matchingJsonPath("$.params.arguments[?(!@.max_total_messages)]")));

        // Full query serialized exact snake_case keys.
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + RO_TOKEN))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_pacing_history")))
                .withRequestBody(matchingJsonPath("$.params.arguments.chat_ids[0]", equalTo("1001")))
                .withRequestBody(matchingJsonPath("$.params.arguments.chat_ids[1]", equalTo("1002")))
                .withRequestBody(matchingJsonPath("$.params.arguments.since", equalTo("1788199200")))
                .withRequestBody(matchingJsonPath("$.params.arguments.until", equalTo("1795975000")))
                .withRequestBody(matchingJsonPath("$.params.arguments.max_chats", equalTo("10")))
                .withRequestBody(matchingJsonPath("$.params.arguments.max_messages_per_chat", equalTo("500")))
                .withRequestBody(matchingJsonPath("$.params.arguments.max_total_messages", equalTo("5000"))));
    }

    @Test
    void resetsAndRetriesOnceOnStaleSessionOverStreamableHttpAndMockClient() {
        stubInitializeLifecycle("sess-ro-1");
        stubPacingHistorySuccess("sess-ro-1", """
                { "since": null, "until": null, "truncated": false, "chats": [] }
                """);

        try (TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(properties(), JSON_MAPPER)) {
            assertThat(ro.getPacingHistory(PacingHistoryQuery.defaults()).chats()).isEmpty();

            stubInitializeLifecycle("sess-ro-2");
            stubSessionNotFound("sess-ro-1");
            stubPacingHistorySuccess("sess-ro-2", """
                    {
                      "since": 100,
                      "until": 200,
                      "truncated": true,
                      "chats": [
                        {
                          "chat_id": 77,
                          "display_name": "Mia",
                          "total_messages_in_window": 10,
                          "truncated": true,
                          "messages": [
                            {
                              "msg_id": 9,
                              "is_outgoing": false,
                              "origin": "peer",
                              "timestamp": 150,
                              "char_len": 12,
                              "ends_with_question": true
                            }
                          ]
                        }
                      ]
                    }
                    """);

            PacingHistoryResponse retried = ro.getPacingHistory(
                    new PacingHistoryQuery(List.of(77L), null, null, null, null, null));
            assertThat(retried.truncated()).isTrue();
            assertThat(retried.chats()).singleElement().satisfies(chat -> {
                assertThat(chat.chatId()).isEqualTo(77L);
                assertThat(chat.displayName()).isEqualTo("Mia");
                assertThat(chat.truncated()).isTrue();
            });
        }

        wireMock.verify(1, postRequestedFor(urlEqualTo("/mcp/ro"))
                .withHeader("Mcp-Session-Id", equalTo("sess-ro-2"))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_pacing_history"))));

        McpSyncClient stale = mock(McpSyncClient.class);
        McpSyncClient fresh = mock(McpSyncClient.class);
        when(stale.callTool(any())).thenThrow(new RuntimeException("MCP session with server terminated"));
        when(fresh.callTool(any())).thenReturn(McpSchema.CallToolResult.builder()
                .structuredContent(new PacingHistoryResponse(10L, 20L, false, List.of()))
                .isError(false)
                .build());

        AtomicInteger opens = new AtomicInteger();
        try (TgCadenceReadOnlyClient ro = new TgCadenceReadOnlyClient(
                JSON_MAPPER, () -> opens.getAndIncrement() == 0 ? stale : fresh)) {
            PacingHistoryResponse response = ro.getPacingHistory(PacingHistoryQuery.recentChats(10L, 20L, 5, 50, 200));
            assertThat(response.since()).isEqualTo(10L);
            assertThat(response.until()).isEqualTo(20L);
        }
        assertThat(opens.get()).isEqualTo(2);
        verify(stale, times(1)).close();
        verify(fresh, times(1)).close();
    }

    @Test
    void failsClosedWhenRoTokenIsBlank() {
        TgCadenceMcpProperties blankRo = new TgCadenceMcpProperties(
                wireMock.baseUrl(), "control-tok", "  ", Duration.ofSeconds(2), Duration.ofSeconds(2));
        try (TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(blankRo, JSON_MAPPER)) {
            assertThatThrownBy(() -> ro.getPacingHistory(PacingHistoryQuery.defaults()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("TG_CADENCE_RO_TOKEN");
        }
    }

    @Test
    void decodesTextOnlyToolContentAndDoesNotRetryToolErrors() {
        stubInitializeLifecycle("sess-ro-text-1");
        String payload = """
                {
                  "since": 1700000000,
                  "until": 1700086400,
                  "truncated": false,
                  "chats": [
                    {
                      "chat_id": 55,
                      "display_name": "Nina",
                      "total_messages_in_window": 1,
                      "truncated": false,
                      "messages": [
                        {
                          "msg_id": 12,
                          "is_outgoing": true,
                          "origin": "human",
                          "timestamp": 1700001000,
                          "char_len": 5,
                          "ends_with_question": false
                        }
                      ]
                    }
                  ]
                }
                """;
        wireMock.stubFor(post(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + RO_TOKEN))
                .withHeader("Mcp-Session-Id", equalTo("sess-ro-text-1"))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_pacing_history")))
                .withRequestBody(matchingJsonPath("$.params.arguments.chat_ids[0]", equalTo("55")))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "jsonrpc": "2.0",
                                  "result": {
                                    "content": [{ "type": "text", "text": %s }],
                                    "isError": false
                                  }
                                }
                                """.formatted(JSON_MAPPER.writeValueAsString(payload)))));

        wireMock.stubFor(post(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + RO_TOKEN))
                .withHeader("Mcp-Session-Id", equalTo("sess-ro-text-1"))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_pacing_history")))
                .withRequestBody(matchingJsonPath("$.params.arguments.chat_ids[0]", equalTo("56")))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "jsonrpc": "2.0",
                                  "result": {
                                    "content": [{ "type": "text", "text": "invalid pacing bounds" }],
                                    "isError": true
                                  }
                                }
                                """)));

        try (TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(properties(), JSON_MAPPER)) {
            PacingHistoryResponse textOnly = ro.getPacingHistory(
                    new PacingHistoryQuery(List.of(55L), null, null, null, null, null));
            assertThat(textOnly.chats()).singleElement().satisfies(chat -> {
                assertThat(chat.chatId()).isEqualTo(55L);
                assertThat(chat.messages()).singleElement().satisfies(msg -> {
                    assertThat(msg.msgId()).isEqualTo(12L);
                    assertThat(msg.origin()).isEqualTo("human");
                    assertThat(msg.charLen()).isEqualTo(5);
                });
            });

            assertThatThrownBy(() -> ro.getPacingHistory(
                    new PacingHistoryQuery(List.of(56L), null, null, null, null, null)))
                    .isInstanceOf(TgCadenceToolException.class)
                    .hasMessageContaining("invalid pacing bounds");
        }

        wireMock.verify(1, postRequestedFor(urlEqualTo("/mcp/ro"))
                .withRequestBody(matchingJsonPath("$.method", equalTo("initialize"))));
        wireMock.verify(2, postRequestedFor(urlEqualTo("/mcp/ro"))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_pacing_history"))));
    }
}
