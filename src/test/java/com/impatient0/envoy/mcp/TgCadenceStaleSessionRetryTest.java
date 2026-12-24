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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.extension.ResponseTransformerV2;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpTransportSessionClosedException;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class TgCadenceStaleSessionRetryTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final String CONTROL_TOKEN = "control-secret-token";
    private static final String RO_TOKEN = "ro-secret-token";

    // Non-static per-test WireMock isolates dynamic ports from MCP SDK LifecycleInitializer's
    // background async re-initialize calls triggered by HTTP 404 responses in prior tests.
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
                wireMock.baseUrl(), CONTROL_TOKEN, RO_TOKEN, Duration.ofSeconds(5), Duration.ofSeconds(5));
    }

    private void stubInitializeLifecycle(String path, String token, String sessionId) {
        String authHeader = "Bearer " + token;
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

    private void stubSessionToolSuccess(
            String path, String token, String sessionId, String toolName, String structuredJson) {
        String authHeader = "Bearer " + token;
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

        wireMock.stubFor(post(urlEqualTo(path))
                .withHeader("Authorization", equalTo(authHeader))
                .withHeader("Mcp-Session-Id", equalTo(sessionId))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo(toolName)))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    private void stubSessionToolNotFound(String path, String token, String sessionId, String toolName) {
        var mapping = post(urlEqualTo(path))
                .withHeader("Authorization", equalTo("Bearer " + token))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo(toolName)));
        if (sessionId != null) {
            mapping = mapping.withHeader("Mcp-Session-Id", equalTo(sessionId));
        }
        wireMock.stubFor(mapping.willReturn(aResponse()
                .withStatus(404)
                .withHeader("Content-Type", "text/plain")
                .withBody("Session not found")));
    }

    private static McpSchema.CallToolResult structuredResult(Object value) {
        return McpSchema.CallToolResult.builder()
                .structuredContent(value)
                .isError(false)
                .build();
    }

    private static McpSchema.CallToolResult textErrorResult(String text) {
        return McpSchema.CallToolResult.builder()
                .addTextContent(text)
                .isError(true)
                .build();
    }

    @Test
    void controlClientResetsAndRetriesOnceOverStreamableHttpAfterServerRestart() {
        stubInitializeLifecycle("/mcp", CONTROL_TOKEN, "sess-control-1");
        stubSessionToolSuccess("/mcp", CONTROL_TOKEN, "sess-control-1", "mint_dialog_token", """
                {
                  "chat_id": 88,
                  "mode": "rw",
                  "exp": 1732563600,
                  "dialog_mcp_url": "http://tg-cadence:8765/mcp/dialog",
                  "dialog_mcp_token": "tok-1"
                }
                """);

        try (TgCadenceControlClient control = TgCadenceControlClient.fromProperties(properties(), JSON_MAPPER)) {
            assertThat(control.mintDialogToken(88L, "rw", 900).dialogMcpToken()).isEqualTo("tok-1");

            // Simulate tg-cadence restart: old session becomes unknown (404), fresh initialize issues sess-control-2.
            stubInitializeLifecycle("/mcp", CONTROL_TOKEN, "sess-control-2");
            stubSessionToolNotFound("/mcp", CONTROL_TOKEN, "sess-control-1", "mint_dialog_token");
            stubSessionToolSuccess("/mcp", CONTROL_TOKEN, "sess-control-2", "mint_dialog_token", """
                    {
                      "chat_id": 88,
                      "mode": "rw",
                      "exp": 1732564500,
                      "dialog_mcp_url": "http://tg-cadence:8765/mcp/dialog",
                      "dialog_mcp_token": "tok-2"
                    }
                    """);

            MintedDialogTokenResponse afterRestart = control.mintDialogToken(88L, "rw", 900);
            assertThat(afterRestart.dialogMcpToken()).isEqualTo("tok-2");
        }

        wireMock.verify(2, postRequestedFor(urlEqualTo("/mcp"))
                .withHeader("Mcp-Session-Id", equalTo("sess-control-1"))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("mint_dialog_token"))));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/mcp"))
                .withHeader("Mcp-Session-Id", equalTo("sess-control-2"))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("mint_dialog_token"))));
    }

    @Test
    void readOnlyClientResetsAndRetriesOnceAcrossAllReadOnlyToolsOverStreamableHttp() {
        stubInitializeLifecycle("/mcp/ro", RO_TOKEN, "sess-ro-1");
        stubSessionToolSuccess("/mcp/ro", RO_TOKEN, "sess-ro-1", "get_inbox_status", """
                { "owner_status": "online", "owner_active_recently": true, "dialogs": [] }
                """);

        try (TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(properties(), JSON_MAPPER)) {
            assertThat(ro.getInboxStatus(InboxStatusQuery.defaults()).ownerStatus()).isEqualTo("online");

            // Restart #1: read_chat fails on sess-ro-1 -> resets to sess-ro-2 and succeeds.
            stubInitializeLifecycle("/mcp/ro", RO_TOKEN, "sess-ro-2");
            stubSessionToolNotFound("/mcp/ro", RO_TOKEN, "sess-ro-1", "read_chat");
            stubSessionToolSuccess("/mcp/ro", RO_TOKEN, "sess-ro-2", "read_chat", """
                    {
                      "chat_id": 42,
                      "display_name": "Alice",
                      "unread_count": 0,
                      "messages": [],
                      "has_more": false
                    }
                    """);
            assertThat(ro.readChat(42L, null, null, null, null).displayName()).isEqualTo("Alice");

            // Restart #2: get_style_profile fails on sess-ro-2 -> resets to sess-ro-3 and succeeds.
            stubInitializeLifecycle("/mcp/ro", RO_TOKEN, "sess-ro-3");
            stubSessionToolNotFound("/mcp/ro", RO_TOKEN, "sess-ro-2", "get_style_profile");
            stubSessionToolSuccess("/mcp/ro", RO_TOKEN, "sess-ro-3", "get_style_profile", """
                    {
                      "result": {
                        "sample_size_turns": 3,
                        "latest_owner_msg_id": 15,
                        "top_emojis": [],
                        "top_reactions": [],
                        "metrics": {
                          "mean_bubbles": 1.0,
                          "median_bubble_chars": 8,
                          "lowercase_frac": 1.0,
                          "trailing_period_frac": 0.0,
                          "emoji_rate": 0.0,
                          "sticker_share": 0.0,
                          "reaction_rate": 0.0
                        },
                        "candidates": []
                      }
                    }
                    """);
            assertThat(ro.getStyleProfile(42L, null, null, null, null)).isPresent()
                    .get()
                    .extracting(StyleProfile::sampleSizeTurns)
                    .isEqualTo(3);

            // Restart #3: get_inbox_status fails on sess-ro-3 -> resets to sess-ro-4 and succeeds.
            stubInitializeLifecycle("/mcp/ro", RO_TOKEN, "sess-ro-4");
            stubSessionToolNotFound("/mcp/ro", RO_TOKEN, "sess-ro-3", "get_inbox_status");
            stubSessionToolSuccess("/mcp/ro", RO_TOKEN, "sess-ro-4", "get_inbox_status", """
                    { "owner_status": "offline", "owner_active_recently": false, "dialogs": [] }
                    """);
            assertThat(ro.getInboxStatus(InboxStatusQuery.defaults()).ownerStatus()).isEqualTo("offline");
        }
    }

    @Test
    void controlAndReadOnlyStopAfterOneRetryWhenNewSessionAlsoFailsWithHttp404() {
        stubInitializeLifecycle("/mcp", CONTROL_TOKEN, "sess-a1");
        stubSessionToolNotFound("/mcp", CONTROL_TOKEN, null, "mint_dialog_token");

        stubInitializeLifecycle("/mcp/ro", RO_TOKEN, "sess-r1");
        stubSessionToolNotFound("/mcp/ro", RO_TOKEN, null, "read_chat");

        try (TgCadenceControlClient control = TgCadenceControlClient.fromProperties(properties(), JSON_MAPPER);
                TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(properties(), JSON_MAPPER)) {
            assertThatThrownBy(() -> control.mintDialogToken(88L, "ro", null))
                    .isInstanceOf(TgCadenceToolException.class);
            assertThatThrownBy(() -> ro.readChat(88L, null, null, null, null))
                    .isInstanceOf(TgCadenceToolException.class);
        }

        wireMock.verify(2, postRequestedFor(urlEqualTo("/mcp"))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("mint_dialog_token"))));
        wireMock.verify(2, postRequestedFor(urlEqualTo("/mcp/ro"))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("read_chat"))));
    }

    @Test
    void doesNotRetryAuth401Or403OrToolPolicyErrorsOverWireMock() {
        stubInitializeLifecycle("/mcp", CONTROL_TOKEN, "sess-a-auth");
        wireMock.stubFor(post(urlEqualTo("/mcp"))
                .withHeader("Authorization", equalTo("Bearer " + CONTROL_TOKEN))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .willReturn(aResponse().withStatus(401).withBody("Unauthorized")));

        stubInitializeLifecycle("/mcp/ro", RO_TOKEN, "sess-r-auth");
        wireMock.stubFor(post(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + RO_TOKEN))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_inbox_status")))
                .willReturn(aResponse().withStatus(403).withBody("Forbidden")));

        wireMock.stubFor(post(urlEqualTo("/mcp/ro"))
                .withHeader("Authorization", equalTo("Bearer " + RO_TOKEN))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("read_chat")))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "jsonrpc": "2.0",
                                  "result": {
                                    "content": [{ "type": "text", "text": "[contact_not_found] unknown chat" }],
                                    "isError": true
                                  }
                                }
                                """)));

        try (TgCadenceControlClient control = TgCadenceControlClient.fromProperties(properties(), JSON_MAPPER);
                TgCadenceReadOnlyClient ro = TgCadenceReadOnlyClient.fromProperties(properties(), JSON_MAPPER)) {
            assertThatThrownBy(() -> control.mintDialogToken(88L, "ro", null))
                    .isInstanceOf(TgCadenceToolException.class);
            assertThatThrownBy(() -> ro.getInboxStatus(InboxStatusQuery.defaults()))
                    .isInstanceOf(TgCadenceToolException.class);
            assertThatThrownBy(() -> ro.readChat(88L, null, null, null, null))
                    .isInstanceOf(TgCadenceToolException.class)
                    .satisfies(ex -> assertThat(((TgCadenceToolException) ex).reason())
                            .isEqualTo(WritePolicyReason.CONTACT_NOT_FOUND));
        }

        wireMock.verify(1, postRequestedFor(urlEqualTo("/mcp"))
                .withRequestBody(matchingJsonPath("$.method", equalTo("initialize"))));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/mcp"))
                .withRequestBody(matchingJsonPath("$.method", equalTo("tools/call"))));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/mcp/ro"))
                .withRequestBody(matchingJsonPath("$.method", equalTo("initialize"))));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/mcp/ro"))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("get_inbox_status"))));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/mcp/ro"))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo("read_chat"))));
    }

    @Test
    void resetsAndRetriesOnceAcrossSdkSessionTerminationExceptions() {
        List<RuntimeException> staleSessionExceptions = List.of(
                new RuntimeException("MCP session with server terminated"),
                new McpTransportSessionNotFoundException("sess-stale"),
                new McpTransportSessionClosedException(),
                new RuntimeException("reactor wrapper", new RuntimeException("MCP session with server terminated")),
                new McpError(new McpSchema.JSONRPCResponse.JSONRPCError(-32000, "Session not found", null)));

        for (RuntimeException failure : staleSessionExceptions) {
            McpSyncClient first = mock(McpSyncClient.class);
            McpSyncClient second = mock(McpSyncClient.class);
            when(first.callTool(any())).thenThrow(failure);
            when(second.callTool(any())).thenReturn(structuredResult(new MintedDialogTokenResponse(
                    42L, "rw", 1732563600L, "http://tg-cadence:8765/mcp/dialog", "fresh-tok")));

            AtomicInteger opens = new AtomicInteger();
            try (TgCadenceControlClient control = new TgCadenceControlClient(
                    JSON_MAPPER, () -> opens.getAndIncrement() == 0 ? first : second)) {
                MintedDialogTokenResponse response = control.mintDialogToken(42L, "ro", null);
                assertThat(response.dialogMcpToken()).isEqualTo("fresh-tok");
            }

            assertThat(opens.get()).isEqualTo(2);
            verify(first, times(1)).close();
            verify(second, times(1)).close();
        }
    }

    @Test
    void doesNotRetryToolIsErrorOrWritePolicyOrInvalidArgumentErrors() {
        McpSyncClient client = mock(McpSyncClient.class);
        when(client.callTool(any()))
                .thenReturn(textErrorResult("Error executing tool read_chat: [human_takeover_active] manual reply"))
                // Even if an application tool returns isError=true mentioning "session not found", do not retry.
                .thenReturn(textErrorResult("peer said session not found"))
                .thenThrow(new McpError(new McpSchema.JSONRPCResponse.JSONRPCError(-32601, "Method not found", null)));

        AtomicInteger opens = new AtomicInteger();
        try (TgCadenceReadOnlyClient ro = new TgCadenceReadOnlyClient(
                JSON_MAPPER, () -> {
                    opens.incrementAndGet();
                    return client;
                })) {
            assertThatThrownBy(() -> ro.readChat(-1L, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(opens.get()).isZero();

            assertThatThrownBy(() -> ro.readChat(42L, null, null, null, null))
                    .isInstanceOf(TgCadenceToolException.class)
                    .satisfies(ex -> assertThat(((TgCadenceToolException) ex).isSilentAbort()).isTrue());

            assertThatThrownBy(() -> ro.readChat(42L, null, null, null, null))
                    .isInstanceOf(TgCadenceToolException.class)
                    .hasMessageContaining("peer said session not found");

            assertThatThrownBy(() -> ro.getStyleProfile(42L, null, null, null, null))
                    .isInstanceOf(TgCadenceToolException.class)
                    .hasMessageContaining("Method not found");

            assertThat(opens.get()).isEqualTo(1);
            verify(client, never()).close();
        }
        verify(client, times(1)).close();
    }

    @Test
    void propagatesTgCadenceToolExceptionWhenReopenFailsDuringRetry() {
        McpSyncClient staleClient = mock(McpSyncClient.class);
        when(staleClient.callTool(any()))
                .thenThrow(new RuntimeException("MCP session with server terminated"));

        AtomicInteger opens = new AtomicInteger();
        try (TgCadenceControlClient control = new TgCadenceControlClient(JSON_MAPPER, () -> {
            if (opens.getAndIncrement() == 0) {
                return staleClient;
            }
            throw new IllegalStateException("connect refused");
        })) {
            assertThatThrownBy(() -> control.mintDialogToken(42L, "ro", null))
                    .isInstanceOf(TgCadenceToolException.class)
                    .hasMessageContaining("connect refused")
                    .satisfies(ex -> assertThat(ex.getSuppressed()).hasSize(1));
        }
        verify(staleClient, times(1)).close();
    }

    @Test
    void concurrentVirtualThreadsResetStaleSessionOnceWithoutClosingFreshClient() throws Exception {
        int threads = 16;
        CountDownLatch allCalledFirstClient = new CountDownLatch(threads);
        AtomicBoolean restarted = new AtomicBoolean(false);
        McpSyncClient staleClient = mock(McpSyncClient.class);
        McpSyncClient freshClient = mock(McpSyncClient.class);

        when(staleClient.callTool(any())).thenAnswer(invocation -> {
            if (!restarted.get()) {
                return structuredResult(new InboxStatusResponse("online", false, null, List.of(), null));
            }
            allCalledFirstClient.countDown();
            allCalledFirstClient.await(5, TimeUnit.SECONDS);
            throw new RuntimeException("MCP session with server terminated");
        });
        when(freshClient.callTool(any())).thenReturn(structuredResult(
                new InboxStatusResponse("online", false, null, List.of(), null)));

        AtomicInteger opens = new AtomicInteger();
        try (TgCadenceReadOnlyClient ro = new TgCadenceReadOnlyClient(JSON_MAPPER, () -> {
            int attempt = opens.getAndIncrement();
            return attempt == 0 ? staleClient : freshClient;
        })) {
            // Warm initial client once so all virtual threads start on staleClient concurrently.
            assertThat(ro.getInboxStatus(InboxStatusQuery.defaults()).ownerStatus()).isEqualTo("online");

            // Now simulate server restart: all concurrent calls on staleClient fail simultaneously.
            restarted.set(true);

            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<InboxStatusResponse>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    futures.add(executor.submit(() -> ro.getInboxStatus(InboxStatusQuery.defaults())));
                }
                for (Future<InboxStatusResponse> future : futures) {
                    assertThat(future.get(10, TimeUnit.SECONDS).ownerStatus()).isEqualTo("online");
                }
            }

            assertThat(opens.get()).isEqualTo(2);
            verify(staleClient, times(1)).close();
            verify(freshClient, never()).close();
        }
        verify(freshClient, times(1)).close();
    }
}
