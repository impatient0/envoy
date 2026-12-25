package com.impatient0.envoy.mcp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.notMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.extension.ResponseTransformerV2;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.impatient0.envoy.testsupport.McpFixtures;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class TgCadenceMcpClientsWireMockTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig()
                    .dynamicPort()
                    .extensions(new JsonRpcIdTransformer()))
            .build();

    /**
     * Copies the JSON-RPC {@code id} field from the incoming request into the stubbed response.
     */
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

    private static void stubMcpSession(String path, String expectedToken, String sessionId) {
        String authHeader = "Bearer " + expectedToken;
        wireMock.stubFor(post(urlEqualTo(path))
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

        wireMock.stubFor(post(urlEqualTo(path))
                .withHeader("Authorization", equalTo(authHeader))
                .withRequestBody(matchingJsonPath("$.method", equalTo("notifications/initialized")))
                .willReturn(aResponse().withStatus(202)));

        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(urlEqualTo(path))
                .withHeader("Authorization", equalTo(authHeader))
                .willReturn(aResponse().withStatus(405)));

        wireMock.stubFor(delete(urlEqualTo(path))
                .withHeader("Authorization", equalTo(authHeader))
                .willReturn(aResponse().withStatus(200)));
    }

    private static void stubToolResult(
            String path, String expectedToken, String toolName, String structuredJson, boolean asTextOnly) {
        String authHeader = "Bearer " + expectedToken;
        String resultBody = asTextOnly
                ? """
                  {
                    "jsonrpc": "2.0",
                    "result": {
                      "content": [{ "type": "text", "text": %s }],
                      "isError": false
                    }
                  }
                  """.formatted(JSON_MAPPER.writeValueAsString(structuredJson))
                : """
                  {
                    "jsonrpc": "2.0",
                    "result": {
                      "content": [{ "type": "text", "text": %s }],
                      "structuredContent": %s,
                      "isError": false
                    }
                  }
                  """.formatted(JSON_MAPPER.writeValueAsString(structuredJson), structuredJson);

        wireMock.stubFor(post(urlEqualTo(path))
                .withHeader("Authorization", equalTo(authHeader))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo(toolName)))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(resultBody)));
    }

    private static void stubToolError(String path, String expectedToken, String toolName, String errorText) {
        String authHeader = "Bearer " + expectedToken;
        String resultBody = """
                {
                  "jsonrpc": "2.0",
                  "result": {
                    "content": [{ "type": "text", "text": %s }],
                    "isError": true
                  }
                }
                """.formatted(JSON_MAPPER.writeValueAsString(errorText));

        wireMock.stubFor(post(urlEqualTo(path))
                .withHeader("Authorization", equalTo(authHeader))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo(toolName)))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(resultBody)));
    }

    @Test
    void dialogClientSendsBearerTokenWithoutEagerSseStreamAndParsesToolsAndErrors() {
        String dialogToken = "dialog-hmac-token-123";
        String dialogUrl = wireMock.baseUrl() + "/mcp/dialog";
        stubMcpSession("/mcp/dialog", dialogToken, "sess-dialog-1");

        stubToolResult("/mcp/dialog", dialogToken, "read_chat", """
                {
                  "chat_id": 42,
                  "display_name": "Alice",
                  "username": "alice",
                  "online_status": "online",
                  "is_typing": false,
                  "unread_count": 1,
                  "human_active_in_chat_recently": false,
                  "last_human_message_at": 1732559500,
                  "messages": [
                    {
                      "chat_id": 42,
                      "msg_id": 100,
                      "is_outgoing": false,
                      "origin": "peer",
                      "text": "yo",
                      "timestamp": 1732560000,
                      "reactions": [],
                      "ingested_at": 1732560001
                    }
                  ],
                  "has_more": false
                }
                """, false);

        stubToolResult("/mcp/dialog", dialogToken, "send_message", """
                {
                  "status": "queued",
                  "job_id": "job-42",
                  "queue_position": 1
                }
                """, true);

        stubToolResult("/mcp/dialog", dialogToken, "get_job_status", """
                {
                  "job_id": "job-42",
                  "chat_id": 42,
                  "job_type": "send_message",
                  "bubbles": [
                    {"text": "hey!", "reply_to_msg_id": 100},
                    {"text": "on my way", "reply_to_msg_id": null}
                  ],
                  "mark_read": true,
                  "status": "sent",
                  "sent_msg_ids": [101, 102],
                  "created_at": 1732560002,
                  "updated_at": 1732560005
                }
                """, false);

        stubToolResult("/mcp/dialog", dialogToken, "cancel_outbound_jobs", """
                {
                  "status": "cancelled",
                  "chat_id": 42,
                  "cancelled_jobs": 2,
                  "closed_viewport": true
                }
                """, false);

        stubToolResult("/mcp/dialog", dialogToken, "search_chat_history", """
                {
                  "chat_id": 42,
                  "query": "coffee",
                  "matches": [
                    {
                      "msg_id": 88,
                      "timestamp": 1732550000,
                      "origin": "peer",
                      "is_outgoing": false,
                      "text": "coffee tomorrow?",
                      "snippet": "coffee tomorrow?"
                    }
                  ]
                }
                """, false);

        stubToolResult("/mcp/dialog", dialogToken, "send_reaction", """
                { "status": "queued", "job_id": "job-react-1", "queue_position": 1 }
                """, false);

        stubToolResult("/mcp/dialog", dialogToken, "send_sticker", """
                { "status": "queued", "job_id": "job-sticker-1", "queue_position": 1 }
                """, false);

        stubToolResult("/mcp/dialog", dialogToken, "edit_message", """
                { "status": "queued", "job_id": "job-edit-1", "queue_position": 1 }
                """, false);

        stubToolResult("/mcp/dialog", dialogToken, "delete_message", """
                { "status": "queued", "job_id": "job-del-1", "queue_position": 1 }
                """, false);

        stubToolResult("/mcp/dialog", dialogToken, "mark_as_read", """
                { "status": "queued", "job_id": "job-read-1", "queue_position": 1 }
                """, false);

        stubToolResult("/mcp/dialog", dialogToken, "leave_chat", """
                { "status": "scheduled", "chat_id": 42, "in_chat": true }
                """, false);

        TgCadenceMcpProperties props = new TgCadenceMcpProperties(
                wireMock.baseUrl(), "admin-tok", "ro-tok", Duration.ofSeconds(5), Duration.ofSeconds(5));
        DialogMcpClientFactory factory = new DialogMcpClientFactory(props, JSON_MAPPER);

        try (DialogMcpClient client = factory.open(dialogUrl, dialogToken)) {
            ReadChatResponse chat = client.readChat(20, null, null, 90L);
            assertThat(chat.chatId()).isEqualTo(42L);
            assertThat(chat.lastHumanMessageAt()).isEqualTo(1_732_559_500L);
            assertThat(chat.daemonTyping()).isFalse();
            assertThat(chat.motorPhase()).isNull();
            assertThat(chat.viewportHoldRemainingSec()).isNull();
            assertThat(chat.messages()).hasSize(1);
            assertThat(chat.messages().getFirst().text()).isEqualTo("yo");

            // Cadence Protocol v1.5–v1.6 §5: ReadChatResponse optional motor telemetry + human_takeover_until deserialize cleanly.
            stubToolResult("/mcp/dialog", dialogToken, "read_chat", """
                    {
                      "chat_id": 42,
                      "display_name": "Alice",
                      "username": "alice",
                      "online_status": "online",
                      "is_typing": false,
                      "unread_count": 0,
                      "human_active_in_chat_recently": true,
                      "human_takeover_until": 1732560015,
                      "daemon_in_chat": true,
                      "last_daemon_in_chat_at": 1732560010,
                      "daemon_typing": true,
                      "motor_phase": "viewport_hold",
                      "viewport_hold_remaining_sec": 37.5,
                      "messages": [],
                      "has_more": false
                    }
                    """, false);
            ReadChatResponse chatV15 = client.readChat(20, null, null, null);
            assertThat(chatV15.daemonInChat()).isTrue();
            assertThat(chatV15.daemonTyping()).isTrue();
            assertThat(chatV15.motorPhase()).isEqualTo("viewport_hold");
            assertThat(chatV15.viewportHoldRemainingSec()).isEqualTo(37.5);
            assertThat(chatV15.humanActiveInChatRecently()).isTrue();
            assertThat(chatV15.humanTakeoverUntil()).isEqualTo(1_732_560_015L);

            OutboundJobQueuedResponse queued = client.sendMessage(
                    List.of(new OutboundBubble("hey!", 100L), OutboundBubble.plain("on my way")),
                    true,
                    0.6,
                    null,
                    null,
                    null,
                    3.5,
                    1.25);
            assertThat(queued.jobId()).isEqualTo("job-42");
            assertThat(queued.queuePosition()).isEqualTo(1);

            OutboundJobRecord job = client.getJobStatus("job-42");
            assertThat(job.status()).isEqualTo("sent");
            assertThat(job.bubbles()).containsExactly(
                    new OutboundBubble("hey!", 100L),
                    new OutboundBubble("on my way", null));
            assertThat(job.sentMsgIds()).containsExactly(101L, 102L);

            CancelOutboundJobsResponse cancelled = client.cancelOutboundJobs("oversized video");
            assertThat(cancelled.status()).isEqualTo("cancelled");
            assertThat(cancelled.chatId()).isEqualTo(42L);
            assertThat(cancelled.cancelledJobs()).isEqualTo(2);
            assertThat(cancelled.closedViewport()).isTrue();

            SearchChatHistoryResponse search = client.searchChatHistory("coffee", 5);
            assertThat(search.matches()).hasSize(1);
            assertThat(search.matches().getFirst().msgId()).isEqualTo(88L);

            assertThat(client.sendReaction(100L, null, true, 0.5, null, null, null, null).jobId())
                    .isEqualTo("job-react-1");
            assertThat(client.sendReaction(100L, "🔥", true, 0.5, 12.0, 4.5, 1.5, 1.4).jobId())
                    .isEqualTo("job-react-1");
            assertThat(client.sendSticker("AgAD_cat_1", null, null, null, null, null, null, null).jobId())
                    .isEqualTo("job-sticker-1");
            assertThat(client.sendSticker("AgAD_cat_1", 100L, true, 0.4, 25.0, 6.0, 2.5, 1.5).jobId())
                    .isEqualTo("job-sticker-1");
            assertThat(client.sendMessage(
                            List.of(OutboundBubble.plain("single")), true, 0.5, 20.0, 5.0, null, 0.0, 1.25)
                    .jobId())
                    .isEqualTo("job-42");
            assertThat(client.editMessage(101L, "updated").jobId()).isEqualTo("job-edit-1");
            assertThat(client.deleteMessage(102L).jobId()).isEqualTo("job-del-1");
            assertThat(client.markAsRead(100L, null, null, null, null, null).jobId()).isEqualTo("job-read-1");
            assertThat(client.markAsRead(100L, 15.0, 3.0, null, null, null).jobId()).isEqualTo("job-read-1");
            assertThat(client.markAsRead(100L, 45.0, 3.0, true, 2.2, 1.35).jobId()).isEqualTo("job-read-1");

            LeaveChatResponse left = client.leaveChat(1.5, 2.0);
            assertThat(left.status()).isEqualTo("scheduled");
            assertThat(left.chatId()).isEqualTo(42L);
            assertThat(left.inChat()).isTrue();
            assertThat(client.leaveChat(null, null).chatId()).isEqualTo(42L);

            assertThatThrownBy(() -> client.sendMessage(List.of(), true, null, null, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendMessage(
                            List.of(OutboundBubble.plain("bad")), true, null, -0.1, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendMessage(
                            List.of(OutboundBubble.plain("bad")), true, null, Double.NaN, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendMessage(
                            List.of(OutboundBubble.plain("bad")), true, null, null, null, null, -0.5, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendMessage(
                            List.of(OutboundBubble.plain("bad")), true, null, null, null, null, null, 0.0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendReaction(
                            100L, "👍", true, null, null, Double.POSITIVE_INFINITY, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendReaction(100L, "👍", true, null, null, null, -1.0, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendReaction(100L, "👍", true, null, null, null, null, -1.0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.markAsRead(100L, -1.0, 0.0, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.markAsRead(100L, 10.0, 1.0, true, -0.5, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.markAsRead(100L, 10.0, 1.0, true, Double.NaN, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.markAsRead(100L, 10.0, 1.0, true, 1.0, 0.0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.leaveChat(-0.5, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendSticker("   ", null, null, null, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendSticker("AgAD_cat_1", 0L, true, null, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendSticker("AgAD_cat_1", null, true, null, -1.0, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendSticker("AgAD_cat_1", null, true, null, null, null, -0.2, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.sendSticker("AgAD_cat_1", null, true, null, null, null, null, Double.NaN))
                    .isInstanceOf(IllegalArgumentException.class);

            // Cadence Protocol v1.8 §6: [sticker_not_found] classifies cleanly as non-silent STICKER_NOT_FOUND.
            stubToolError(
                    "/mcp/dialog",
                    dialogToken,
                    "send_sticker",
                    "Error executing tool send_sticker: [sticker_not_found] Unknown sticker_id");
            assertThatThrownBy(() -> client.sendSticker("missing_id", null, null, null, null, null, null, null))
                    .isInstanceOf(TgCadenceToolException.class)
                    .satisfies(ex -> {
                        TgCadenceToolException toolEx = (TgCadenceToolException) ex;
                        assertThat(toolEx.reason()).isEqualTo(WritePolicyReason.STICKER_NOT_FOUND);
                        assertThat(toolEx.isSilentAbort()).isFalse();
                        assertThat(toolEx.detail()).isEqualTo("Unknown sticker_id");
                    });

            // Now stub [human_takeover_active] error and verify silent-abort classification.
            stubToolError(
                    "/mcp/dialog",
                    dialogToken,
                    "send_message",
                    "Error executing tool send_message: [human_takeover_active] Owner replied manually");

            assertThatThrownBy(() -> client.sendMessage(
                            List.of(OutboundBubble.plain("hello?")), true, null, null, null, null, null, null))
                    .isInstanceOf(TgCadenceToolException.class)
                    .satisfies(ex -> {
                        TgCadenceToolException toolEx = (TgCadenceToolException) ex;
                        assertThat(toolEx.reason()).isEqualTo(WritePolicyReason.HUMAN_TAKEOVER_ACTIVE);
                        assertThat(toolEx.isSilentAbort()).isTrue();
                        assertThat(toolEx.detail()).isEqualTo("Owner replied manually");
                    });
        }

        // Confirm /mcp/dialog tool call omitted chat_id and sent Bearer token.
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/dialog"))
                .withHeader("Authorization", equalTo("Bearer " + dialogToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("read_chat")))
                .withRequestBody(matchingJsonPath("$.params.arguments.after_msg_id", equalTo("90"))));
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/dialog"))
                .withHeader("Authorization", equalTo("Bearer " + dialogToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("send_reaction")))
                .withRequestBody(matchingJsonPath("$.params.arguments.msg_id", equalTo("100")))
                .withRequestBody(matchingJsonPath("$.params.arguments.reading_pause_sec", equalTo("1.5")))
                .withRequestBody(matchingJsonPath("$.params.arguments.media_ingestion_speed", equalTo("1.4"))));
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/dialog"))
                .withHeader("Authorization", equalTo("Bearer " + dialogToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("send_sticker")))
                .withRequestBody(matchingJsonPath("$.params.arguments.sticker_id", equalTo("AgAD_cat_1")))
                .withRequestBody(matchingJsonPath("$.params.arguments.reply_to_msg_id", equalTo("100")))
                .withRequestBody(matchingJsonPath("$.params.arguments.hold_in_chat_sec", equalTo("25.0")))
                .withRequestBody(matchingJsonPath("$.params.arguments.offline_delay_sec", equalTo("6.0")))
                .withRequestBody(matchingJsonPath("$.params.arguments.reading_pause_sec", equalTo("2.5")))
                .withRequestBody(matchingJsonPath("$.params.arguments.media_ingestion_speed", equalTo("1.5"))));
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/dialog"))
                .withHeader("Authorization", equalTo("Bearer " + dialogToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("send_message")))
                .withRequestBody(matchingJsonPath("$.params.arguments.bubbles[0].text", equalTo("hey!")))
                .withRequestBody(matchingJsonPath("$.params.arguments.bubbles[0].reply_to_msg_id", equalTo("100")))
                .withRequestBody(matchingJsonPath("$.params.arguments.bubbles[1].text", equalTo("on my way")))
                .withRequestBody(matchingJsonPath("$.params.arguments.bubbles[1][?(!@.reply_to_msg_id)]"))
                .withRequestBody(matchingJsonPath("$.params.arguments.reading_pause_sec", equalTo("3.5")))
                .withRequestBody(matchingJsonPath("$.params.arguments.media_ingestion_speed", equalTo("1.25")))
                .withRequestBody(matchingJsonPath("$.params.arguments[?(!@.text)]"))
                .withRequestBody(matchingJsonPath("$.params.arguments[?(!@.reply_to_msg_id)]")));
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/dialog"))
                .withHeader("Authorization", equalTo("Bearer " + dialogToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("send_message")))
                .withRequestBody(matchingJsonPath("$.params.arguments.hold_in_chat_sec", equalTo("20.0")))
                .withRequestBody(matchingJsonPath("$.params.arguments.offline_delay_sec", equalTo("5.0")))
                .withRequestBody(matchingJsonPath("$.params.arguments.reading_pause_sec", equalTo("0.0")))
                .withRequestBody(matchingJsonPath("$.params.arguments.media_ingestion_speed", equalTo("1.25"))));
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/dialog"))
                .withHeader("Authorization", equalTo("Bearer " + dialogToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("mark_as_read")))
                .withRequestBody(matchingJsonPath("$.params.arguments.hold_in_chat_sec", equalTo("15.0")))
                .withRequestBody(matchingJsonPath("$.params.arguments.offline_delay_sec", equalTo("3.0")))
                .withRequestBody(matchingJsonPath("$.params.arguments[?(!@.typing_delay_sec)]")));
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/dialog"))
                .withHeader("Authorization", equalTo("Bearer " + dialogToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("mark_as_read")))
                .withRequestBody(matchingJsonPath("$.params.arguments.hold_in_chat_sec", equalTo("45.0")))
                .withRequestBody(matchingJsonPath("$.params.arguments.start_typing", equalTo("true")))
                .withRequestBody(matchingJsonPath("$.params.arguments.typing_delay_sec", equalTo("2.2")))
                .withRequestBody(matchingJsonPath("$.params.arguments.media_ingestion_speed", equalTo("1.35"))));
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/dialog"))
                .withHeader("Authorization", equalTo("Bearer " + dialogToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("leave_chat")))
                .withRequestBody(matchingJsonPath("$.params.arguments.after_sec", equalTo("1.5")))
                .withRequestBody(matchingJsonPath("$.params.arguments.offline_delay_sec", equalTo("2.0"))));
    }

    @Test
    void controlAndReadOnlyStaticClientsHitRespectiveSurfacesWithConfiguredTokens() {
        String controlToken = "control-secret-token";
        String roToken = "ro-secret-token";

        stubMcpSession("/mcp", controlToken, "sess-control-1");
        stubMcpSession("/mcp/ro", roToken, "sess-ro-1");

        stubToolResult("/mcp", controlToken, "mint_dialog_token", """
                {
                  "chat_id": 88,
                  "mode": "rw",
                  "exp": 1732563600,
                  "dialog_mcp_url": "http://tg-cadence:8765/mcp/dialog",
                  "dialog_mcp_token": "minted-single-chat-jwt"
                }
                """, false);

        stubToolResult("/mcp", controlToken, "cancel_outbound_jobs", """
                {
                  "status": "cancelled",
                  "chat_id": 88,
                  "cancelled_jobs": 1,
                  "closed_viewport": true
                }
                """, false);

        stubToolResult("/mcp/ro", roToken, "get_inbox_status", """
                {
                  "owner_status": "offline",
                  "owner_active_recently": false,
                  "dialogs": [
                    {
                      "chat_id": 88,
                      "display_name": "Bob",
                      "last_human_message_at": 1732560100,
                      "unread_count": 3
                    }
                  ]
                }
                """, false);

        stubToolResult("/mcp/ro", roToken, "read_chat", """
                {
                  "chat_id": 88,
                  "display_name": "Bob",
                  "last_human_message_at": 1732560100,
                  "unread_count": 0,
                  "messages": [],
                  "has_more": false
                }
                """, false);

        TgCadenceMcpProperties props = new TgCadenceMcpProperties(
                wireMock.baseUrl(), controlToken, roToken, Duration.ofSeconds(5), Duration.ofSeconds(5));

        try (TgCadenceControlClient control = TgCadenceControlClient.fromProperties(props, JSON_MAPPER);
                TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(props, JSON_MAPPER)) {
            MintedDialogTokenResponse minted = control.mintDialogToken(88L, "rw", 3600);
            assertThat(minted.chatId()).isEqualTo(88L);
            assertThat(minted.mode()).isEqualTo("rw");
            assertThat(minted.dialogMcpToken()).isEqualTo("minted-single-chat-jwt");
            assertThat(minted.toString())
                    .doesNotContain("minted-single-chat-jwt")
                    .contains("[REDACTED]");

            CancelOutboundJobsResponse cancelled = control.cancelOutboundJobs(88L, "manual pause");
            assertThat(cancelled.chatId()).isEqualTo(88L);
            assertThat(cancelled.cancelledJobs()).isEqualTo(1);
            assertThat(cancelled.closedViewport()).isTrue();

            InboxStatusResponse inbox = ro.getInboxStatus(InboxStatusQuery.defaults());
            assertThat(inbox.ownerStatus()).isEqualTo("offline");
            assertThat(inbox.dialogs()).hasSize(1);
            assertThat(inbox.dialogs().getFirst().chatId()).isEqualTo(88L);
            assertThat(inbox.dialogs().getFirst().lastHumanMessageAt()).isEqualTo(1_732_560_100L);

            ReadChatResponse roChat = ro.readChat(88L, null, null, null, null);
            assertThat(roChat.chatId()).isEqualTo(88L);
            assertThat(roChat.displayName()).isEqualTo("Bob");
            assertThat(roChat.lastHumanMessageAt()).isEqualTo(1_732_560_100L);

            // get_style_profile returns wrapped v1.7 StyleProfile or null on cold start.
            stubToolResult("/mcp/ro", roToken, "get_style_profile", """
                    {
                      "result": {
                        "sample_size_turns": 5,
                        "latest_owner_msg_id": 42,
                        "top_emojis": ["😅"],
                        "top_reactions": ["👍"],
                        "metrics": {
                          "mean_bubbles": 2.0,
                          "median_bubble_chars": 12,
                          "lowercase_frac": 0.9,
                          "trailing_period_frac": 0.0,
                          "emoji_rate": 0.1,
                          "sticker_share": 0.0,
                          "reaction_rate": 0.2
                        },
                        "candidates": [
                          {
                            "snippet_id": "s1",
                            "kind": "reply",
                            "messages": [
                              {
                                "msg_id": 40,
                                "role": "peer",
                                "timestamp": 1732560000,
                                "text": "yo?",
                                "reply_to_msg_id": null,
                                "media_type": null,
                                "sticker_emoji": null,
                                "reactions": []
                              },
                              {
                                "msg_id": 41,
                                "role": "owner",
                                "timestamp": 1732560010,
                                "text": "yep",
                                "reply_to_msg_id": null,
                                "media_type": null,
                                "sticker_emoji": null,
                                "reactions": []
                              },
                              {
                                "msg_id": 42,
                                "role": "owner",
                                "timestamp": 1732560012,
                                "text": "omw",
                                "reply_to_msg_id": null,
                                "media_type": "sticker",
                                "sticker_emoji": "💀",
                                "sticker_id": "AgAD_style_1",
                                "sticker_set_name": "cat_memes_pack",
                                "sticker_animated": true,
                                "reactions": []
                              }
                            ]
                          }
                        ]
                      }
                    }
                    """, false);
            var style = ro.getStyleProfile(88L, 90, 6, 1800, 8).orElseThrow();
            assertThat(style.sampleSizeTurns()).isEqualTo(5);
            assertThat(style.latestOwnerMsgId()).isEqualTo(42L);
            assertThat(style.metrics()).isNotNull();
            assertThat(style.metrics().meanBubbles()).isEqualTo(2.0);
            assertThat(style.candidates()).hasSize(1);
            assertThat(style.candidates().getFirst().snippetId()).isEqualTo("s1");
            assertThat(style.candidates().getFirst().messages()).hasSize(3);
            StyleCandidateMessage stickerMsg = style.candidates().getFirst().messages().get(2);
            assertThat(stickerMsg.stickerId()).isEqualTo("AgAD_style_1");
            assertThat(stickerMsg.stickerSetName()).isEqualTo("cat_memes_pack");
            assertThat(stickerMsg.stickerAnimated()).isTrue();

            assertThatThrownBy(() -> ro.getStyleProfile(88L, null, 0, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ro.getStyleProfile(88L, 0, 6, 1800))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ro.getStyleProfile(88L, 90, 6, 30))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ro.getStyleProfile(88L, 90, 6, 1800, 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ro.getStyleProfile(88L, 90, 6, 1800, 13))
                    .isInstanceOf(IllegalArgumentException.class);

            stubToolResult("/mcp/ro", roToken, "get_style_profile", """
                    { "result": null }
                    """, false);
            assertThat(ro.getStyleProfile(99L, null, null, null, null)).isEmpty();
        }

        wireMock.verify(postRequestedFor(urlEqualTo("/mcp"))
                .withHeader("Authorization", equalTo("Bearer " + controlToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("mint_dialog_token")))
                .withRequestBody(matchingJsonPath("$.params.arguments.chat_id", equalTo("88")))
                .withRequestBody(matchingJsonPath("$.params.arguments.mode", equalTo("rw")))
                .withRequestBody(matchingJsonPath("$.params.arguments.ttl_sec", equalTo("3600"))));
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp"))
                .withHeader("Authorization", equalTo("Bearer " + controlToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("cancel_outbound_jobs")))
                .withRequestBody(matchingJsonPath("$.params.arguments.chat_id", equalTo("88")))
                .withRequestBody(matchingJsonPath("$.params.arguments.reason", equalTo("manual pause"))));

        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + roToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_inbox_status")))
                .withRequestBody(notMatching(".*volume_window_days.*")));
        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + roToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_style_profile")))
                .withRequestBody(matchingJsonPath("$.params.arguments.chat_id", equalTo("88")))
                .withRequestBody(matchingJsonPath("$.params.arguments.lookback_days", equalTo("90")))
                .withRequestBody(matchingJsonPath("$.params.arguments.max_candidates", equalTo("6")))
                .withRequestBody(matchingJsonPath("$.params.arguments.max_prompt_gap_sec", equalTo("1800")))
                .withRequestBody(matchingJsonPath("$.params.arguments.max_exchange_turns", equalTo("8"))));
    }

    @Test
    void getStickerEmojiContextAndMediaMetadataDeserializeV18FieldsAndValidateBounds() throws Exception {
        String roToken = "ro-secret-token";
        stubMcpSession("/mcp/ro", roToken, "sess-ro-v18");
        stubToolResult("/mcp/ro", roToken, "get_sticker_emoji_context", """
                {
                  "chat_id": 1001,
                  "sample_size_sticker_msgs": 18,
                  "latest_owner_msg_id": 862710,
                  "stickers": [
                    {
                      "sticker_id": "AgAD_example_unique_id",
                      "sticker_set_name": "cat_memes_pack",
                      "sticker_emoji": "💀",
                      "animated": true,
                      "owner_send_count": 5,
                      "sample_msg_id": 862701,
                      "samples": [
                        {
                          "messages": [
                            {
                              "msg_id": 862700,
                              "role": "peer",
                              "timestamp": 1796678000,
                              "text": "I deployed straight to prod on Friday",
                              "reply_to_msg_id": null,
                              "media_type": null,
                              "sticker_emoji": null,
                              "sticker_id": null,
                              "sticker_set_name": null,
                              "sticker_animated": null,
                              "reactions": []
                            },
                            {
                              "msg_id": 862701,
                              "role": "owner",
                              "timestamp": 1796678012,
                              "text": null,
                              "reply_to_msg_id": null,
                              "media_type": "sticker",
                              "sticker_emoji": "💀",
                              "sticker_id": "AgAD_example_unique_id",
                              "sticker_set_name": "cat_memes_pack",
                              "sticker_animated": true,
                              "reactions": []
                            }
                          ]
                        }
                      ]
                    }
                  ],
                  "emojis": [
                    {
                      "emoji": "✨",
                      "owner_send_count": 9,
                      "samples": [
                        {
                          "messages": [
                            {
                              "msg_id": 862709,
                              "role": "peer",
                              "timestamp": 1796679000,
                              "text": "the build broke again",
                              "reply_to_msg_id": null,
                              "media_type": null,
                              "sticker_emoji": null,
                              "sticker_id": null,
                              "sticker_set_name": null,
                              "sticker_animated": null,
                              "reactions": []
                            },
                            {
                              "msg_id": 862710,
                              "role": "owner",
                              "timestamp": 1796679015,
                              "text": "love that for us ✨",
                              "reply_to_msg_id": null,
                              "media_type": null,
                              "sticker_emoji": null,
                              "sticker_id": null,
                              "sticker_set_name": null,
                              "sticker_animated": null,
                              "reactions": []
                            }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """, false);

        TgCadenceMcpProperties props = new TgCadenceMcpProperties(
                wireMock.baseUrl(), "ctrl", roToken, Duration.ofSeconds(5), Duration.ofSeconds(5));
        try (TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(props, JSON_MAPPER)) {
            StickerEmojiContextResponse resp = ro.getStickerEmojiContext(1001L, 180, 15, 10, null, 3, 4);
            assertThat(resp.chatId()).isEqualTo(1001L);
            assertThat(resp.sampleSizeStickerMsgs()).isEqualTo(18);
            assertThat(resp.latestOwnerMsgId()).isEqualTo(862710L);
            assertThat(resp.stickers()).hasSize(1);
            var sticker = resp.stickers().getFirst();
            assertThat(sticker.stickerId()).isEqualTo("AgAD_example_unique_id");
            assertThat(sticker.stickerSetName()).isEqualTo("cat_memes_pack");
            assertThat(sticker.stickerEmoji()).isEqualTo("💀");
            assertThat(sticker.animated()).isTrue();
            assertThat(sticker.ownerSendCount()).isEqualTo(5);
            assertThat(sticker.sampleMsgId()).isEqualTo(862701L);
            assertThat(sticker.samples()).hasSize(1);
            assertThat(sticker.samples().getFirst().messages()).hasSize(2);
            assertThat(resp.emojis()).hasSize(1);
            assertThat(resp.emojis().getFirst().emoji()).isEqualTo("✨");
            assertThat(resp.emojis().getFirst().ownerSendCount()).isEqualTo(9);

            assertThatThrownBy(() -> ro.getStickerEmojiContext(0L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ro.getStickerEmojiContext(1001L, 366, null, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ro.getStickerEmojiContext(1001L, null, 51, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ro.getStickerEmojiContext(1001L, null, null, 31, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ro.getStickerEmojiContext(1001L, null, null, null, null, 11, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ro.getStickerEmojiContext(1001L, null, null, null, null, null, 11))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + roToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_sticker_emoji_context")))
                .withRequestBody(matchingJsonPath("$.params.arguments.chat_id", equalTo("1001")))
                .withRequestBody(matchingJsonPath("$.params.arguments.lookback_days", equalTo("180")))
                .withRequestBody(matchingJsonPath("$.params.arguments.max_stickers", equalTo("15")))
                .withRequestBody(matchingJsonPath("$.params.arguments.max_emojis", equalTo("10")))
                .withRequestBody(matchingJsonPath("$.params.arguments.samples_per_item", equalTo("3")))
                .withRequestBody(matchingJsonPath("$.params.arguments.context_messages_before", equalTo("4"))));

        MediaMetadata meta = JSON_MAPPER.readValue("""
                {
                  "file_name": "sticker.webp",
                  "mime_type": "image/webp",
                  "sticker_emoji": "💀",
                  "size_bytes": 12345,
                  "sticker_id": "AgAD_example_unique_id",
                  "sticker_set_name": "cat_memes_pack",
                  "sticker_animated": false
                }
                """, MediaMetadata.class);
        assertThat(meta.stickerId()).isEqualTo("AgAD_example_unique_id");
        assertThat(meta.stickerSetName()).isEqualTo("cat_memes_pack");
        assertThat(meta.stickerAnimated()).isFalse();
        MediaMetadata legacyMeta = McpFixtures.mediaMetadata(null, "sticker.webp", "image/webp", "💀", 12345L);
        assertThat(legacyMeta.stickerId()).isNull();
        assertThat(legacyMeta.stickerSetName()).isNull();
        assertThat(legacyMeta.stickerAnimated()).isNull();
    }

    @Test
    void getStickerEmojiContextDeserializesV19ReactionsAndValidatesMaxReactions() throws Exception {
        String roToken = "ro-secret-token";
        stubMcpSession("/mcp/ro", roToken, "sess-ro-v19");
        stubToolResult("/mcp/ro", roToken, "get_sticker_emoji_context", """
                {
                  "chat_id": 1002,
                  "sample_size_sticker_msgs": 4,
                  "sample_size_reaction_msgs": 14,
                  "latest_owner_msg_id": 862714,
                  "stickers": [],
                  "emojis": [],
                  "reactions": [
                    {
                      "emoji": "🔥",
                      "owner_reaction_count": 6,
                      "samples": [
                        {
                          "messages": [
                            {
                              "msg_id": 862714,
                              "role": "peer",
                              "timestamp": 1796679500,
                              "text": "booked the ramen place for 8pm",
                              "reactions": [
                                { "emoji": "🔥", "count": 1, "chosen": true }
                              ]
                            }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """, false);

        TgCadenceMcpProperties props = new TgCadenceMcpProperties(
                wireMock.baseUrl(), "ctrl", roToken, Duration.ofSeconds(5), Duration.ofSeconds(5));
        try (TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(props, JSON_MAPPER)) {
            StickerEmojiContextResponse resp = ro.getStickerEmojiContext(1002L, 180, 15, 10, 18, 3, 4);
            assertThat(resp.chatId()).isEqualTo(1002L);
            assertThat(resp.sampleSizeStickerMsgs()).isEqualTo(4);
            assertThat(resp.sampleSizeReactionMsgs()).isEqualTo(14);
            assertThat(resp.reactions()).hasSize(1);
            var reaction = resp.reactions().getFirst();
            assertThat(reaction.emoji()).isEqualTo("🔥");
            assertThat(reaction.ownerReactionCount()).isEqualTo(6);
            assertThat(reaction.samples()).hasSize(1);
            assertThat(reaction.samples().getFirst().messages().getFirst().reactions())
                    .singleElement()
                    .satisfies(r -> {
                        assertThat(r.emoji()).isEqualTo("🔥");
                        assertThat(r.chosen()).isTrue();
                    });

            // v1.8 compatibility: missing sample_size_reaction_msgs & reactions defaults to 0 / [].
            StickerEmojiContextResponse v18 = JSON_MAPPER.readValue("""
                    {"chat_id": 1002, "sample_size_sticker_msgs": 2, "stickers": [], "emojis": []}
                    """, StickerEmojiContextResponse.class);
            assertThat(v18.sampleSizeReactionMsgs()).isZero();
            assertThat(v18.reactions()).isEmpty();

            assertThatThrownBy(() -> ro.getStickerEmojiContext(1002L, null, null, null, 0, null, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("maxReactions");
            assertThatThrownBy(() -> ro.getStickerEmojiContext(1002L, null, null, null, 31, null, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("maxReactions");
        }

        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + roToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_sticker_emoji_context")))
                .withRequestBody(matchingJsonPath("$.params.arguments.chat_id", equalTo("1002")))
                .withRequestBody(matchingJsonPath("$.params.arguments.max_reactions", equalTo("18"))));
    }

    @Test
    void getInboxStatusPassesOptInVolumeWindowDaysAndValidatesBounds() {
        String roToken = "ro-secret-token";
        stubMcpSession("/mcp/ro", roToken, "sess-ro-vol");
        stubToolResult("/mcp/ro", roToken, "get_inbox_status", """
                {
                  "owner_status": "offline",
                  "owner_active_recently": false,
                  "dialogs": [
                    {
                      "chat_id": 88,
                      "display_name": "Bob",
                      "unread_count": 2,
                      "volume_chars": 8420,
                      "volume_min_msg_id": 310
                    },
                    {
                      "chat_id": 89,
                      "display_name": "VoiceOnly",
                      "unread_count": 1,
                      "volume_chars": 0,
                      "volume_min_msg_id": null
                    }
                  ]
                }
                """, false);

        TgCadenceMcpProperties props = new TgCadenceMcpProperties(
                wireMock.baseUrl(), "ctrl", roToken, Duration.ofSeconds(5), Duration.ofSeconds(5));

        assertThatThrownBy(() -> new InboxStatusQuery(null, null, null, null, null, null, null, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("volumeWindowDays");
        assertThatThrownBy(() -> new InboxStatusQuery(null, null, null, null, null, null, null, 91))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("volumeWindowDays");

        try (TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(props, JSON_MAPPER)) {
            InboxStatusResponse response = ro.getInboxStatus(
                    new InboxStatusQuery(50, null, null, null, null, false, null, 7));
            assertThat(response.dialogs()).hasSize(2);
            assertThat(response.dialogs().get(0).volumeChars()).isEqualTo(8420L);
            assertThat(response.dialogs().get(0).volumeMinMsgId()).isEqualTo(310L);
            assertThat(response.dialogs().get(1).volumeChars()).isZero();
            assertThat(response.dialogs().get(1).volumeMinMsgId()).isNull();
        }

        wireMock.verify(postRequestedFor(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + roToken))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_inbox_status")))
                .withRequestBody(matchingJsonPath("$.params.arguments.volume_window_days", equalTo("7"))));
    }

    @Test
    void staticClientsFailClosedWhenTokensAreBlank() {
        TgCadenceMcpProperties blankProps = new TgCadenceMcpProperties(
                wireMock.baseUrl(), "  ", null, Duration.ofSeconds(2), Duration.ofSeconds(2));

        assertThat(blankProps.toString()).doesNotContain("controlToken=  ");
        try (TgCadenceControlClient control = TgCadenceControlClient.fromProperties(blankProps, JSON_MAPPER);
                TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(blankProps, JSON_MAPPER)) {
            assertThatThrownBy(() -> control.mintDialogToken(42L, "ro", null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("TG_CADENCE_CONTROL_TOKEN");
            assertThatThrownBy(() -> ro.getInboxStatus(InboxStatusQuery.defaults()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("TG_CADENCE_RO_TOKEN");
        }
    }
}
