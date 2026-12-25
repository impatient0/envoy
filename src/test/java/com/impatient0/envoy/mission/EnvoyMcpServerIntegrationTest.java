package com.impatient0.envoy.mission;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.extension.ResponseTransformerV2;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.InboxDialogSummary;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideSchema;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.ScheduledWake;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.webhook.PeerMessageWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

// Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
// WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EnvoyMcpServerIntegrationTest {

    private static final String TEST_MCP_TOKEN = "hermes-envoy-mcp-secret-token";
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    static Path tempDir;

    @RegisterExtension
    static WireMockExtension tgCadenceWireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().extensions(new JsonRpcIdTransformer()))
            .build();

    private static Path policyCopy;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) throws Exception {
        policyCopy = tempDir.resolve("policies.yaml");
        Files.copy(Path.of("config/policies.yaml"), policyCopy);
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("mcp-server.db").toAbsolutePath());
        registry.add("envoy.policy.config-path", () -> policyCopy.toAbsolutePath().toString());
        registry.add("envoy.mcp-server.token", () -> TEST_MCP_TOKEN);
        registry.add("envoy.mcp-server.endpoint", () -> "/mcp");
        registry.add("envoy.tg-cadence.base-url", () -> tgCadenceWireMock.baseUrl());
        registry.add("envoy.tg-cadence.control-token", () -> "control-tok");
        registry.add("envoy.tg-cadence.ro-token", () -> "ro-tok");
        registry.add("envoy.scheduler.enabled", () -> "false");
        registry.add("envoy.missions.deadline-sweep-enabled", () -> "false");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ShadowDraftRepository shadowDraftRepository;

    @Autowired
    private DirectiveRepository directiveRepository;

    @Autowired
    private PolicyResolver policyResolver;

    @Autowired
    private PolicyCatalogProvider policyCatalogProvider;

    @Autowired
    private PolicyOverrideService policyOverrideService;

    @Autowired
    private ContactSettingsService contactSettingsService;

    @Autowired
    private ScheduledWakeService scheduledWakeService;

    @Autowired
    private ScheduledWakeRepository scheduledWakeRepository;

    @Autowired
    private IncomingBurstSettler incomingBurstSettler;

    private static final AtomicReference<List<InboxDialogSummary>> INBOX_DIALOGS_REF = new AtomicReference<>(List.of(
            McpFixtures.inboxDialogSummary(
                    201L, "Alice", "alice", "offline", null, false, 0,
                    false, false, null, null, null, null, null),
            McpFixtures.inboxDialogSummary(
                    202L, "Bob", "bob", "offline", null, false, 0,
                    false, false, null, null, null, null, null)));

    @TestConfiguration
    static class StubTgCadenceConfig {

        @Bean
        @Primary
        TgCadenceReadOnlyOperations stubReadOnlyOperations() {
            return new TgCadenceReadOnlyOperations() {
                @Override
                public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                    return new InboxStatusResponse("offline", false, null, INBOX_DIALOGS_REF.get(), null);
                }

                @Override
                public ReadChatResponse readChat(
                        long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                    throw new UnsupportedOperationException();
                }
            };
        }

        @Bean
        @Primary
        TgCadenceControlClient stubControlClient(TgCadenceMcpProperties props, JsonMapper mapper) {
            TgCadenceControlClient realClient = TgCadenceControlClient.fromProperties(props, mapper);
            return new TgCadenceControlClient(mapper, () -> {
                throw new UnsupportedOperationException();
            }) {
                @Override
                public MintedDialogTokenResponse mintDialogToken(long chatId, String mode, Integer ttlSec) {
                    return new MintedDialogTokenResponse(
                            chatId,
                            mode == null ? "ro" : mode,
                            Instant.now().plusSeconds(ttlSec == null ? 900 : ttlSec).getEpochSecond(),
                            props.baseUrl() + "/mcp/dialog",
                            "dialog-tok-" + chatId + "-" + (mode == null ? "ro" : mode));
                }

                @Override
                public CancelOutboundJobsResponse cancelOutboundJobs(long chatId, String reason) {
                    return realClient.cancelOutboundJobs(chatId, reason);
                }

                @Override
                public void close() {
                    realClient.close();
                    super.close();
                }
            };
        }
    }

    @Test
    void enforcesBearerAuthAndServesAllNineOwnerControlV3ToolsOverStatelessStreamableHttp() throws Exception {
        contactSettingsService.updateSettings(201L, List.of("friend"), null, true, "alice_ext", false, "test");
        contactSettingsService.updateSettings(202L, List.of("friend", "shadow"), null, true, "bob_ext", false, "test");
        String mcpUrl = "http://127.0.0.1:" + port + "/mcp";
        HttpClient rawHttp = HttpClient.newHttpClient();

        // 1. Missing and invalid Bearer tokens fail with 401.
        HttpResponse<String> unauth = rawHttp.send(
                HttpRequest.newBuilder(URI.create(mcpUrl))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unauth.statusCode()).isEqualTo(401);

        HttpResponse<String> wrongAuth = rawHttp.send(
                HttpRequest.newBuilder(URI.create(mcpUrl))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer wrong-token")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(wrongAuth.statusCode()).isEqualTo(401);

        // 2. Valid Bearer token connects via real MCP SDK client.
        HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport.builder(
                        "http://127.0.0.1:" + port)
                .endpoint("/mcp")
                .openConnectionOnStartup(false)
                .jsonMapper(new JacksonMcpJsonMapper(JSON_MAPPER))
                .connectTimeout(Duration.ofSeconds(5))
                .addHttpRequestCustomizer((req, method, uri, body, ctx) ->
                        req.setHeader("Authorization", "Bearer " + TEST_MCP_TOKEN))
                .build();

        try (McpSyncClient client = McpClient.sync(transport)
                .clientInfo(McpSchema.Implementation.builder("hermes-test", "0.1.0").build())
                .requestTimeout(Duration.ofSeconds(10))
                .build()) {
            McpSchema.InitializeResult initResult = client.initialize();
            assertThat(initResult.instructions())
                    .isNotBlank()
                    .contains("human owner")
                    .contains("driving agent")
                    .contains("Envoy")
                    .contains("resolve_draft")
                    .contains("set_chat_pause")
                    .contains("start_mission")
                    .contains("continue_mission")
                    .contains("cancel_mission")
                    .doesNotContain("dispatch_outreach")
                    .doesNotContain("set_chat_directive")
                    .doesNotContain("clear_chat_directive")
                    .doesNotContain("approve_draft")
                    .doesNotContain("pause_chat")
                    .doesNotContain("resume_chat")
                    .doesNotContainIgnoringCase("hermes");

            McpSchema.ListToolsResult listed = client.listTools();
            Map<String, McpSchema.Tool> toolsByName = new LinkedHashMap<>();
            for (McpSchema.Tool t : listed.tools()) {
                toolsByName.put(t.name(), t);
            }
            assertThat(toolsByName).hasSize(9);
            assertThat(toolsByName.keySet()).containsExactlyInAnyOrder(
                    "list_contacts",
                    "update_contact_settings",
                    "set_chat_pause",
                    "start_mission",
                    "continue_mission",
                    "cancel_mission",
                    "get_missions",
                    "resolve_draft",
                    "get_envoy_status");

            // Check ToolAnnotations
            assertThat(toolsByName.get("list_contacts").annotations().readOnlyHint()).isTrue();
            assertThat(toolsByName.get("list_contacts").annotations().destructiveHint()).isFalse();
            assertThat(toolsByName.get("list_contacts").annotations().idempotentHint()).isTrue();
            assertThat(toolsByName.get("list_contacts").annotations().openWorldHint()).isFalse();
            assertThat(toolsByName.get("update_contact_settings").annotations().readOnlyHint()).isFalse();
            assertThat(toolsByName.get("update_contact_settings").annotations().idempotentHint()).isTrue();
            assertThat(toolsByName.get("set_chat_pause").annotations().readOnlyHint()).isFalse();
            assertThat(toolsByName.get("set_chat_pause").annotations().idempotentHint()).isTrue();
            assertThat(toolsByName.get("get_missions").annotations().readOnlyHint()).isTrue();
            assertThat(toolsByName.get("get_missions").annotations().idempotentHint()).isTrue();
            assertThat(toolsByName.get("resolve_draft").annotations().readOnlyHint()).isFalse();
            assertThat(toolsByName.get("resolve_draft").annotations().destructiveHint()).isFalse();
            assertThat(toolsByName.get("resolve_draft").annotations().idempotentHint()).isFalse();
            assertThat(toolsByName.get("get_envoy_status").annotations().readOnlyHint()).isTrue();
            assertThat(toolsByName.get("cancel_mission").annotations().destructiveHint()).isTrue();
            assertThat(toolsByName.get("start_mission").annotations().readOnlyHint()).isFalse();

            // 3. list_contacts with chat_ids (exact batch pre-flight eligibility, deduplication, not_found, & mutual exclusivity)
            McpSchema.CallToolResult eligRes = client.callTool(McpSchema.CallToolRequest.builder("list_contacts")
                    .arguments(Map.of("chat_ids", List.of(201, 202, 999, 201)))
                    .build());
            assertThat(eligRes.isError()).isFalse();
            JsonNode eligJson = JSON_MAPPER.readTree(((McpSchema.TextContent) eligRes.content().getFirst()).text());
            assertThat(eligJson.get("contacts")).hasSize(3);
            assertThat(eligJson.get("contacts").get(0).get("chat_id").asLong()).isEqualTo(201L);
            assertThat(eligJson.get("contacts").get(0).get("found").asBoolean()).isTrue();
            assertThat(eligJson.get("contacts").get(0).get("outreach_eligible").asBoolean()).isTrue();
            assertThat(eligJson.get("contacts").get(0).get("shadow_draft_eligible").asBoolean()).isTrue();
            assertThat(eligJson.get("contacts").get(0).get("temporary_autonomy_eligible").asBoolean()).isTrue();
            assertThat(eligJson.get("contacts").get(0).get("effective_mode").asString()).isEqualTo("autonomous");
            assertThat(eligJson.get("contacts").get(0).get("temporary_autonomy_active").asBoolean()).isFalse();
            assertThat(eligJson.get("contacts").get(0).has("ineligible_reason")).isFalse();
            assertThat(eligJson.get("contacts").get(0).get("external_peer_id").asString()).isEqualTo("alice_ext");
            assertThat(eligJson.get("contacts").get(1).get("chat_id").asLong()).isEqualTo(202L);
            assertThat(eligJson.get("contacts").get(1).get("found").asBoolean()).isTrue();
            assertThat(eligJson.get("contacts").get(1).get("ineligible_reason").asString()).isEqualTo("shadow_draft_only");
            assertThat(eligJson.get("contacts").get(1).get("shadow_draft_eligible").asBoolean()).isTrue();
            assertThat(eligJson.get("contacts").get(1).get("temporary_autonomy_eligible").asBoolean()).isTrue();
            assertThat(eligJson.get("contacts").get(2).get("chat_id").asLong()).isEqualTo(999L);
            assertThat(eligJson.get("contacts").get(2).get("found").asBoolean()).isFalse();
            assertThat(eligJson.get("contacts").get(2).get("outreach_eligible").asBoolean()).isFalse();
            assertThat(eligJson.get("contacts").get(2).get("shadow_draft_eligible").asBoolean()).isFalse();
            assertThat(eligJson.get("contacts").get(2).get("temporary_autonomy_eligible").asBoolean()).isFalse();
            assertThat(eligJson.get("contacts").get(2).get("ineligible_reason").asString()).isEqualTo("not_found");

            // Reject empty chat_ids or combining chat_ids with filter parameters
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("list_contacts")
                    .arguments(Map.of("chat_ids", List.of()))
                    .build()).isError()).isTrue();
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("list_contacts")
                    .arguments(Map.of("chat_ids", List.of(201), "tags", List.of("friend")))
                    .build()).isError()).isTrue();
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("list_contacts")
                    .arguments(Map.of("chat_ids", List.of(201), "mode", "autonomous"))
                    .build()).isError()).isTrue();
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("list_contacts")
                    .arguments(Map.of("chat_ids", List.of(201), "paused_only", true))
                    .build()).isError()).isTrue();
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("list_contacts")
                    .arguments(Map.of("chat_ids", List.of(201), "include_unconfigured", true))
                    .build()).isError()).isTrue();

            // 4. Required definition_of_done enforcement, execution_mode schema, and all-or-nothing start_mission eligibility
            assertThat(toolsByName.get("start_mission").inputSchema().get("required"))
                    .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.list(String.class))
                    .containsExactlyInAnyOrder("targets", "objective", "definition_of_done");
            @SuppressWarnings("unchecked")
            Map<String, Object> startProps =
                    (Map<String, Object>) toolsByName.get("start_mission").inputSchema().get("properties");
            assertThat(startProps).containsKeys("proactive", "execution_mode").doesNotContainKey("allow_shadow_drafts");
            @SuppressWarnings("unchecked")
            Map<String, Object> continueProps =
                    (Map<String, Object>) toolsByName.get("continue_mission").inputSchema().get("properties");
            assertThat(continueProps).containsKey("execution_mode").doesNotContainKey("allow_shadow_drafts");
            @SuppressWarnings("unchecked")
            Map<String, Object> cancelProps =
                    (Map<String, Object>) toolsByName.get("cancel_mission").inputSchema().get("properties");
            assertThat(cancelProps).containsKeys("mission_id", "chat_id", "reason");

            for (String toolName : List.of("start_mission", "continue_mission")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> props =
                        (Map<String, Object>) toolsByName.get(toolName).inputSchema().get("properties");
                @SuppressWarnings("unchecked")
                Map<String, Object> urgencyProp = (Map<String, Object>) props.get("urgency");
                assertThat((String) urgencyProp.get("description"))
                        .contains("availability_windows")
                        .contains("bypasses quiet hours");
            }

            McpSchema.CallToolResult missingDodStart = client.callTool(McpSchema.CallToolRequest.builder("start_mission")
                    .arguments(Map.of(
                            "targets", List.of(201),
                            "objective", "Ask about lunch"))
                    .build());
            assertThat(missingDodStart.isError()).isTrue();
            assertThat(((McpSchema.TextContent) missingDodStart.content().getFirst()).text())
                    .contains("definition_of_done");

            McpSchema.CallToolResult blankDodPassive = client.callTool(McpSchema.CallToolRequest.builder("start_mission")
                    .arguments(Map.of(
                            "targets", List.of(201),
                            "objective", "Tell Alice",
                            "proactive", false,
                            "definition_of_done", "   "))
                    .build());
            assertThat(blankDodPassive.isError()).isTrue();
            assertThat(((McpSchema.TextContent) blankDodPassive.content().getFirst()).text())
                    .contains("definition_of_done is required");

            McpSchema.CallToolResult missingTempDeadline = client.callTool(McpSchema.CallToolRequest.builder("start_mission")
                    .arguments(Map.of(
                            "targets", List.of(202),
                            "objective", "Ask Bob",
                            "definition_of_done", "Bob confirms",
                            "execution_mode", "temporary_autonomy"))
                    .build());
            assertThat(missingTempDeadline.isError()).isTrue();
            assertThat(((McpSchema.TextContent) missingTempDeadline.content().getFirst()).text())
                    .contains("deadline_at is required");

            McpSchema.CallToolResult rejectedStart = client.callTool(McpSchema.CallToolRequest.builder("start_mission")
                    .arguments(Map.of(
                            "targets", List.of(201, 202),
                            "objective", "Ask about lunch",
                            "definition_of_done", "Peer confirms lunch"))
                    .build());
            assertThat(rejectedStart.isError()).isTrue();
            assertThat(((McpSchema.TextContent) rejectedStart.content().getFirst()).text())
                    .contains("shadow_draft_only");

            // 5. Valid start_mission -> get_missions (all, single mission_id, error cases) -> cancel_mission -> get_missions(status)
            McpSchema.CallToolResult started = client.callTool(McpSchema.CallToolRequest.builder("start_mission")
                    .arguments(Map.of(
                            "targets", List.of(Map.of("chat_id", 201, "objective", "Ask Alice about lunch")),
                            "objective", "Lunch plan",
                            "definition_of_done", "Alice confirms time"))
                    .build());
            assertThat(started.isError()).isFalse();
            JsonNode missionJson = JSON_MAPPER.readTree(((McpSchema.TextContent) started.content().getFirst()).text());
            String missionId = missionJson.get("mission_id").asString();
            assertThat(missionJson.get("directives").get(0).get("one_shot").asBoolean()).isFalse();
            assertThat(missionJson.get("directives").get(0).get("temporary_autonomy").asBoolean()).isFalse();

            // 5b. Passive one-shot start_mission with temporary_autonomy on shadow_draft 202 elevates effective_mode
            // while keeping base policy_mode unchanged, and does not auto-resolve on resolve_draft(approve).
            McpSchema.CallToolResult oneShotMissionRes = client.callTool(
                    McpSchema.CallToolRequest.builder("start_mission")
                            .arguments(Map.of(
                                    "targets", List.of(202),
                                    "objective", "Tell Bob the deck is ready",
                                    "definition_of_done", "Send announcement",
                                    "one_shot", true,
                                    "proactive", false,
                                    "execution_mode", "temporary_autonomy",
                                    "deadline_at", Instant.now().plusSeconds(1800).toString()))
                            .build());
            assertThat(oneShotMissionRes.isError()).isFalse();
            JsonNode oneShotMissionJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) oneShotMissionRes.content().getFirst()).text());
            String oneShotMissionId = oneShotMissionJson.get("mission_id").asString();
            assertThat(oneShotMissionJson.get("directives").get(0).get("one_shot").asBoolean()).isTrue();
            assertThat(oneShotMissionJson.get("directives").get(0).get("temporary_autonomy").asBoolean()).isTrue();
            String oneShotDirId = oneShotMissionJson.get("directives").get(0).get("directive_id").asString();

            McpSchema.CallToolResult elevatedLookup = client.callTool(McpSchema.CallToolRequest.builder("list_contacts")
                    .arguments(Map.of("chat_ids", List.of(202)))
                    .build());
            JsonNode elevatedBob = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) elevatedLookup.content().getFirst()).text()).get("contacts").get(0);
            assertThat(elevatedBob.get("policy_mode").asString()).isEqualTo("shadow_draft");
            assertThat(elevatedBob.get("effective_mode").asString()).isEqualTo("autonomous");
            assertThat(elevatedBob.get("temporary_autonomy_active").asBoolean()).isTrue();

            McpSchema.CallToolResult listedMissions = client.callTool(
                    McpSchema.CallToolRequest.builder("get_missions").arguments(Map.of()).build());
            assertThat(listedMissions.isError()).isFalse();
            JsonNode listedMissionsJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) listedMissions.content().getFirst()).text());
            assertThat(listedMissionsJson.get("missions")).hasSize(2);

            McpSchema.CallToolResult singleMissionRes = client.callTool(
                    McpSchema.CallToolRequest.builder("get_missions")
                            .arguments(Map.of("mission_id", missionId))
                            .build());
            assertThat(singleMissionRes.isError()).isFalse();
            JsonNode singleMissionJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) singleMissionRes.content().getFirst()).text());
            assertThat(singleMissionJson.get("missions")).hasSize(1);
            assertThat(singleMissionJson.get("missions").get(0).get("definition_of_done").asString())
                    .isEqualTo("Alice confirms time");
            assertThat(singleMissionJson.get("missions").get(0).get("directives")).hasSize(1);

            assertThat(client.callTool(McpSchema.CallToolRequest.builder("get_missions")
                    .arguments(Map.of("mission_id", missionId, "status", "active"))
                    .build()).isError()).isTrue();
            McpSchema.CallToolResult missingMissionRes = client.callTool(
                    McpSchema.CallToolRequest.builder("get_missions")
                            .arguments(Map.of("mission_id", "mission-missing"))
                            .build());
            assertThat(missingMissionRes.isError()).isTrue();
            assertThat(((McpSchema.TextContent) missingMissionRes.content().getFirst()).text())
                    .contains("Mission not found: mission-missing");

            // Cancel Bob's temp-autonomy mission via per-chat cancel_mission so Bob reverts cleanly before step 8 assertions
            McpSchema.CallToolResult cancelBobRes = client.callTool(
                    McpSchema.CallToolRequest.builder("cancel_mission")
                            .arguments(Map.of("mission_id", oneShotMissionId, "chat_id", 202, "reason", "Done"))
                            .build());
            assertThat(cancelBobRes.isError()).isFalse();
            assertThat(((McpSchema.TextContent) cancelBobRes.content().getFirst()).text()).contains("\"status\":\"cancelled\"");
            // Re-seed passive one-shot directive as standalone legacy row to verify resolve_draft doesn't mutate it
            directiveRepository.insert(new Directive(
                    oneShotDirId + "-legacy", null, 202L, "Bob",
                    "Legacy announcement", "Send announcement", true, "active",
                    null, null, null, false, false, null, Instant.now(), Instant.now(), null));

            McpSchema.CallToolResult cancelRes = client.callTool(
                    McpSchema.CallToolRequest.builder("cancel_mission")
                            .arguments(Map.of("mission_id", missionId, "reason", "Plans changed"))
                            .build());
            assertThat(cancelRes.isError()).isFalse();
            assertThat(((McpSchema.TextContent) cancelRes.content().getFirst()).text()).contains("\"status\":\"cancelled\"");

            McpSchema.CallToolResult cancelledMissionsRes = client.callTool(
                    McpSchema.CallToolRequest.builder("get_missions")
                            .arguments(Map.of("status", "cancelled"))
                            .build());
            assertThat(cancelledMissionsRes.isError()).isFalse();
            JsonNode cancelledMissionsJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) cancelledMissionsRes.content().getFirst()).text());
            assertThat(cancelledMissionsJson.get("missions")).hasSize(2);
            assertThat(cancelledMissionsJson.get("missions"))
                    .extracting(n -> n.get("mission_id").asString())
                    .containsExactlyInAnyOrder(missionId, oneShotMissionId);

            // 6. resolve_draft(approve | discard) via stubbed /mcp/dialog WireMock does not blindly mutate active one_shot directives
            stubDialogMcpSendMessage("job-approved-1");
            shadowDraftRepository.insert(new ShadowDraft(
                    "draft-mcp-1", 202L, "[\"hey Bob, deck is ready!\"]", "note", "pending", 50L, Instant.now(), null));
            shadowDraftRepository.insert(new ShadowDraft(
                    "draft-mcp-discard", 202L, "[\"drop me\"]", "note", "pending", 51L, Instant.now(), null));

            assertThat(client.callTool(McpSchema.CallToolRequest.builder("resolve_draft")
                    .arguments(Map.of("draft_id", "draft-mcp-discard", "decision", "discard", "edited_bubbles", List.of("x")))
                    .build()).isError()).isTrue();
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("resolve_draft")
                    .arguments(Map.of("draft_id", "draft-mcp-discard", "decision", "discard", "edited_bubbles", List.of()))
                    .build()).isError()).isTrue();
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("resolve_draft")
                    .arguments(Map.of("draft_id", "draft-mcp-discard", "decision", "invalid"))
                    .build()).isError()).isTrue();

            McpSchema.CallToolResult discardRes = client.callTool(
                    McpSchema.CallToolRequest.builder("resolve_draft")
                            .arguments(Map.of("draft_id", "draft-mcp-discard", "decision", "discard"))
                            .build());
            assertThat(discardRes.isError()).isFalse();
            assertThat(((McpSchema.TextContent) discardRes.content().getFirst()).text())
                    .contains("\"status\":\"discarded\"");

            McpSchema.CallToolResult approveRes = client.callTool(
                    McpSchema.CallToolRequest.builder("resolve_draft")
                            .arguments(Map.of("draft_id", "draft-mcp-1", "decision", "approve"))
                            .build());
            assertThat(approveRes.isError()).isFalse();
            assertThat(((McpSchema.TextContent) approveRes.content().getFirst()).text())
                    .contains("\"status\":\"approved\"")
                    .contains("\"job_id\":\"job-approved-1\"");
            Directive stillActiveOneShot = directiveRepository.findById(oneShotDirId + "-legacy").orElseThrow();
            assertThat(stillActiveOneShot.status()).isEqualTo("active");

            // 7. get_envoy_status
            McpSchema.CallToolResult envoyStatus = client.callTool(
                    McpSchema.CallToolRequest.builder("get_envoy_status").arguments(Map.of()).build());
            assertThat(envoyStatus.isError()).isFalse();
            assertThat(((McpSchema.TextContent) envoyStatus.content().getFirst()).text())
                    .contains("\"telemetry_24h\"")
                    .contains("\"active_missions\":0");

            // 8. Owner Control Protocol v2.0 contact-management tools (list_contacts with eligibility, update_contact_settings, set_chat_pause)
            // 8a. list_contacts default (configured only, null fields omitted, found & eligibility populated)
            McpSchema.CallToolResult listConfiguredRes = client.callTool(
                    McpSchema.CallToolRequest.builder("list_contacts").arguments(Map.of()).build());
            assertThat(listConfiguredRes.isError()).isFalse();
            JsonNode listConfiguredJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) listConfiguredRes.content().getFirst()).text());
            assertThat(listConfiguredJson.get("contacts")).hasSize(2);
            JsonNode aliceSummary = listConfiguredJson.get("contacts").get(0);
            assertThat(aliceSummary.get("chat_id").asLong()).isEqualTo(201L);
            assertThat(aliceSummary.get("found").asBoolean()).isTrue();
            assertThat(aliceSummary.get("configured").asBoolean()).isTrue();
            assertThat(aliceSummary.get("policy_profile").asString()).isEqualTo("friend");
            assertThat(aliceSummary.get("policy_mode").asString()).isEqualTo("autonomous");
            assertThat(aliceSummary.get("autonomy_paused").asBoolean()).isFalse();
            assertThat(aliceSummary.get("outreach_eligible").asBoolean()).isTrue();
            assertThat(aliceSummary.get("shadow_draft_eligible").asBoolean()).isTrue();
            assertThat(aliceSummary.has("ineligible_reason")).isFalse();
            assertThat(aliceSummary.get("external_peer_id").asString()).isEqualTo("alice_ext");
            assertThat(aliceSummary.has("display_name")).isFalse();
            assertThat(aliceSummary.has("username")).isFalse();
            assertThat(aliceSummary.has("unread_count")).isFalse();
            assertThat(aliceSummary.has("paused_at")).isFalse();

            JsonNode bobSummary = listConfiguredJson.get("contacts").get(1);
            assertThat(bobSummary.get("chat_id").asLong()).isEqualTo(202L);
            assertThat(bobSummary.get("found").asBoolean()).isTrue();
            assertThat(bobSummary.get("outreach_eligible").asBoolean()).isFalse();
            assertThat(bobSummary.get("shadow_draft_eligible").asBoolean()).isTrue();
            assertThat(bobSummary.get("ineligible_reason").asString()).isEqualTo("shadow_draft_only");

            // 9b. list_contacts filtering by tags & mode
            McpSchema.CallToolResult filterByTagsRes = client.callTool(
                    McpSchema.CallToolRequest.builder("list_contacts")
                            .arguments(Map.of("tags", List.of("friend", "shadow")))
                            .build());
            assertThat(filterByTagsRes.isError()).isFalse();
            JsonNode filterByTagsJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) filterByTagsRes.content().getFirst()).text());
            assertThat(filterByTagsJson.get("contacts")).hasSize(1);
            assertThat(filterByTagsJson.get("contacts").get(0).get("chat_id").asLong()).isEqualTo(202L);

            McpSchema.CallToolResult filterByModeRes = client.callTool(
                    McpSchema.CallToolRequest.builder("list_contacts")
                            .arguments(Map.of("mode", "autonomous"))
                            .build());
            assertThat(filterByModeRes.isError()).isFalse();
            JsonNode filterByModeJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) filterByModeRes.content().getFirst()).text());
            assertThat(filterByModeJson.get("contacts")).hasSize(1);
            assertThat(filterByModeJson.get("contacts").get(0).get("chat_id").asLong()).isEqualTo(201L);

            McpSchema.CallToolResult invalidModeFilter = client.callTool(
                    McpSchema.CallToolRequest.builder("list_contacts")
                            .arguments(Map.of("mode", "invalid_mode"))
                            .build());
            assertThat(invalidModeFilter.isError()).isTrue();

            // 9c. update_contact_settings mutations + validation errors
            McpSchema.CallToolResult updatedBob = client.callTool(
                    McpSchema.CallToolRequest.builder("update_contact_settings")
                            .arguments(Map.of(
                                    "chat_id", 202,
                                    "tags", List.of("client"),
                                    "mode_override", "shadow_draft",
                                    "clear_external_peer_id", true))
                            .build());
            assertThat(updatedBob.isError()).isFalse();
            JsonNode updatedBobJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) updatedBob.content().getFirst()).text());
            assertThat(updatedBobJson.get("policy_profile").asString()).isEqualTo("client");
            assertThat(updatedBobJson.get("policy_mode").asString()).isEqualTo("shadow_draft");
            assertThat(updatedBobJson.get("mode_override").asString()).isEqualTo("shadow_draft");
            assertThat(updatedBobJson.has("external_peer_id")).isFalse();

            McpSchema.CallToolResult clearedBobOverride = client.callTool(
                    McpSchema.CallToolRequest.builder("update_contact_settings")
                            .arguments(Map.of(
                                    "chat_id", 202,
                                    "clear_mode_override", true,
                                    "external_peer_id", "bob_client_ext"))
                            .build());
            assertThat(clearedBobOverride.isError()).isFalse();
            JsonNode clearedBobJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) clearedBobOverride.content().getFirst()).text());
            assertThat(clearedBobJson.get("policy_mode").asString()).isEqualTo("autonomous");
            assertThat(clearedBobJson.has("mode_override")).isFalse();
            assertThat(clearedBobJson.get("external_peer_id").asString()).isEqualTo("bob_client_ext");

            // Reject conflicting clear flags, blank external_peer_id, and active mode without runnable model
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("update_contact_settings")
                    .arguments(Map.of("chat_id", 202, "mode_override", "ignore", "clear_mode_override", true))
                    .build()).isError()).isTrue();
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("update_contact_settings")
                    .arguments(Map.of("chat_id", 202, "external_peer_id", "x", "clear_external_peer_id", true))
                    .build()).isError()).isTrue();
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("update_contact_settings")
                    .arguments(Map.of("chat_id", 202, "external_peer_id", "   "))
                    .build()).isError()).isTrue();
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("update_contact_settings")
                    .arguments(Map.of("chat_id", 204, "tags", List.of(), "mode_override", "autonomous"))
                    .build()).isError()).isTrue();

            // 8d. set_chat_pause(paused=true) -> cancels wakes & burst, invokes tg-cadence cancel_outbound_jobs, then set_chat_pause(paused=false)
            stubControlMcpCancelOutboundJobs();
            long wakeId = scheduledWakeService.scheduleProactiveWake(
                    201L, "mission:test", Instant.now().plusSeconds(300), Instant.now().plusSeconds(300), "normal", null, null, "{}");
            incomingBurstSettler.submitPeerMessage(new PeerMessageWebhookPayload(
                    "peer_message",
                    201L,
                    "Alice",
                    "alice",
                    1,
                    false,
                    null,
                    new WebhookBurstMessage(991L, "ping", null, null, null, Instant.now().toString(), false, null),
                    null));

            McpSchema.CallToolResult blankPauseReason = client.callTool(
                    McpSchema.CallToolRequest.builder("set_chat_pause")
                            .arguments(Map.of("chat_id", 201, "paused", true, "reason", "  "))
                            .build());
            assertThat(blankPauseReason.isError()).isTrue();

            McpSchema.CallToolResult pauseRes = client.callTool(
                    McpSchema.CallToolRequest.builder("set_chat_pause")
                            .arguments(Map.of("chat_id", 201, "paused", true, "reason", "owner taking over"))
                            .build());
            assertThat(pauseRes.isError()).isFalse();
            JsonNode pauseJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) pauseRes.content().getFirst()).text());
            assertThat(pauseJson.get("autonomy_paused").asBoolean()).isTrue();
            assertThat(pauseJson.get("autonomy_paused_reason").asString()).isEqualTo("owner taking over");
            assertThat(pauseJson.hasNonNull("paused_at")).isTrue();
            assertThat(scheduledWakeRepository.findById(wakeId).orElseThrow().status()).isEqualTo("cancelled");
            assertThat(scheduledWakeRepository.findPendingByChatId(201L)).isEmpty();
            tgCadenceWireMock.verify(postRequestedFor(urlEqualTo("/mcp"))
                    .withRequestBody(containing("\"cancel_outbound_jobs\""))
                    .withRequestBody(containing("\"owner taking over\"")));

            McpSchema.CallToolResult pausedOnlyRes = client.callTool(
                    McpSchema.CallToolRequest.builder("list_contacts")
                            .arguments(Map.of("paused_only", true))
                            .build());
            assertThat(pausedOnlyRes.isError()).isFalse();
            JsonNode pausedOnlyJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) pausedOnlyRes.content().getFirst()).text());
            assertThat(pausedOnlyJson.get("contacts")).hasSize(1);
            assertThat(pausedOnlyJson.get("contacts").get(0).get("chat_id").asLong()).isEqualTo(201L);
            assertThat(pausedOnlyJson.get("contacts").get(0).get("ineligible_reason").asString())
                    .isEqualTo("autonomy_paused");

            // 8e. list_contacts(include_unconfigured=true) merges unconfigured 203, enriches metadata,
            // and reconciles last_human_message_at > paused_at to auto-unpause 201.
            long futureHumanMsgSec = Instant.now().plusSeconds(60).getEpochSecond();
            INBOX_DIALOGS_REF.set(List.of(
                    McpFixtures.inboxDialogSummary(
                            201L, "Alice", "alice", "offline", null, false, 2,
                            false, false, futureHumanMsgSec, futureHumanMsgSec, true, "human", null),
                    McpFixtures.inboxDialogSummary(
                            202L, "Bob", "bob", "offline", null, false, 1,
                            false, false, null, null, null, null, null),
                    McpFixtures.inboxDialogSummary(
                            203L, "Charlie", "charlie", "online", null, false, 3,
                            false, false, null, null, null, null, null)));

            McpSchema.CallToolResult mergedRes = client.callTool(
                    McpSchema.CallToolRequest.builder("list_contacts")
                            .arguments(Map.of("include_unconfigured", true))
                            .build());
            assertThat(mergedRes.isError()).isFalse();
            JsonNode mergedJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) mergedRes.content().getFirst()).text());
            assertThat(mergedJson.get("contacts")).hasSize(3);
            JsonNode reconciledAlice = mergedJson.get("contacts").get(0);
            assertThat(reconciledAlice.get("chat_id").asLong()).isEqualTo(201L);
            assertThat(reconciledAlice.get("found").asBoolean()).isTrue();
            assertThat(reconciledAlice.get("configured").asBoolean()).isTrue();
            assertThat(reconciledAlice.get("autonomy_paused").asBoolean()).isFalse();
            assertThat(reconciledAlice.get("outreach_eligible").asBoolean()).isTrue();
            assertThat(reconciledAlice.has("ineligible_reason")).isFalse();
            assertThat(reconciledAlice.has("autonomy_paused_reason")).isFalse();
            assertThat(reconciledAlice.has("paused_at")).isFalse();
            assertThat(reconciledAlice.get("display_name").asString()).isEqualTo("Alice");
            assertThat(reconciledAlice.get("username").asString()).isEqualTo("alice");
            assertThat(reconciledAlice.get("unread_count").asInt()).isEqualTo(2);

            JsonNode charlie = mergedJson.get("contacts").get(2);
            assertThat(charlie.get("chat_id").asLong()).isEqualTo(203L);
            assertThat(charlie.get("found").asBoolean()).isTrue();
            assertThat(charlie.get("configured").asBoolean()).isFalse();
            assertThat(charlie.get("tags")).isEmpty();
            assertThat(charlie.get("policy_profile").asString()).isEqualTo("untagged");
            assertThat(charlie.get("policy_mode").asString()).isEqualTo("ignore");
            assertThat(charlie.get("outreach_eligible").asBoolean()).isFalse();
            assertThat(charlie.get("shadow_draft_eligible").asBoolean()).isFalse();
            assertThat(charlie.get("ineligible_reason").asString()).isEqualTo("policy_mode_ignore");
            assertThat(charlie.get("display_name").asString()).isEqualTo("Charlie");
            assertThat(charlie.get("username").asString()).isEqualTo("charlie");
            assertThat(charlie.get("unread_count").asInt()).isEqualTo(3);

            // 8f. Explicit pause followed by idempotent set_chat_pause(paused=false), rejecting non-blank reason on resume
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("set_chat_pause")
                    .arguments(Map.of("chat_id", 202, "paused", true, "reason", "check"))
                    .build()).isError()).isFalse();
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("set_chat_pause")
                    .arguments(Map.of("chat_id", 202, "paused", false, "reason", "unexpected"))
                    .build()).isError()).isTrue();
            McpSchema.CallToolResult resumeFirst = client.callTool(
                    McpSchema.CallToolRequest.builder("set_chat_pause")
                            .arguments(Map.of("chat_id", 202, "paused", false))
                            .build());
            assertThat(resumeFirst.isError()).isFalse();
            JsonNode resumeFirstJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) resumeFirst.content().getFirst()).text());
            assertThat(resumeFirstJson.get("autonomy_paused").asBoolean()).isFalse();
            assertThat(resumeFirstJson.has("autonomy_paused_reason")).isFalse();
            assertThat(resumeFirstJson.has("paused_at")).isFalse();

            McpSchema.CallToolResult resumeIdempotent = client.callTool(
                    McpSchema.CallToolRequest.builder("set_chat_pause")
                            .arguments(Map.of("chat_id", 202, "paused", false))
                            .build());
            assertThat(resumeIdempotent.isError()).isFalse();
            assertThat(JSON_MAPPER.readTree(((McpSchema.TextContent) resumeIdempotent.content().getFirst()).text())
                    .get("autonomy_paused").asBoolean()).isFalse();

            // 10. Owner Control Protocol v1.3: enriched ContactSummary, 10-arg update_contact_settings,
            // physical blast-radius isolation, atomic validation rollback, and reload_policies override preservation.
            @SuppressWarnings("unchecked")
            Map<String, Object> updateSchemaProps =
                    (Map<String, Object>) toolsByName.get("update_contact_settings").inputSchema().get("properties");
            assertThat(updateSchemaProps).hasSize(10).containsKeys(
                    "chat_id",
                    "tags",
                    "mode_override",
                    "clear_mode_override",
                    "external_peer_id",
                    "clear_external_peer_id",
                    "availability_windows",
                    "allow_emergency_quiet_hours_bypass",
                    "instructions",
                    "clear_policy_fields");

            // Seed Dashboard-only override (toolpack) on chat 201 to verify MCP never exposes or clears it.
            policyOverrideService.patchScope(
                    PolicyOverrideSchema.ScopeType.CHAT,
                    "201",
                    Map.of("toolpack", tools.jackson.databind.node.StringNode.valueOf("client")),
                    "admin");

            // Seed a pending wake clamped into the future with an earlier raw_wake_at; updating availability_windows
            // over /mcp must re-clamp it via PolicyChangeListener -> ScheduledWakeService.reclampPendingWakes(201).
            Instant mcpNow = Instant.now();
            Instant rawTarget = mcpNow.plusSeconds(45);
            Instant clampedTarget = mcpNow.plusSeconds(3600);
            long mcpReclampWakeId = scheduledWakeService.scheduleProactiveWake(
                    201L, "mission:v13-reclamp", clampedTarget, rawTarget, "normal", null, null, "{}");
            assertThat(scheduledWakeRepository.findById(mcpReclampWakeId).orElseThrow().wakeAt())
                    .isEqualTo(clampedTarget);

            McpSchema.CallToolResult v13OpenWindow = client.callTool(
                    McpSchema.CallToolRequest.builder("update_contact_settings")
                            .arguments(Map.of(
                                    "chat_id", 201,
                                    "availability_windows", List.of("00:00-23:59")))
                            .build());
            assertThat(v13OpenWindow.isError()).isFalse();
            assertThat(scheduledWakeRepository.findById(mcpReclampWakeId).orElseThrow().wakeAt())
                    .isEqualTo(rawTarget);
            scheduledWakeService.cancelPendingByReason(201L, "mission:v13-reclamp");

            McpSchema.CallToolResult v13Update = client.callTool(
                    McpSchema.CallToolRequest.builder("update_contact_settings")
                            .arguments(Map.of(
                                    "chat_id", 201,
                                    "mode_override", "shadow_draft",
                                    "availability_windows", List.of("13:00-17:00", "09:00-11:00"),
                                    "allow_emergency_quiet_hours_bypass", false,
                                    "instructions", List.of("Keep updates concise.", "Never promise weekend calls.")))
                            .build());
            assertThat(v13Update.isError()).isFalse();
            JsonNode v13Summary = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) v13Update.content().getFirst()).text());
            assertThat(v13Summary.get("mode_override").asString()).isEqualTo("shadow_draft");
            assertThat(v13Summary.get("availability_windows"))
                    .extracting(JsonNode::asString)
                    .containsExactly("09:00-11:00", "13:00-17:00");
            assertThat(v13Summary.get("allow_emergency_quiet_hours_bypass").asBoolean()).isFalse();
            assertThat(v13Summary.get("instructions_override"))
                    .extracting(JsonNode::asString)
                    .containsExactly("Keep updates concise.", "Never promise weekend calls.");
            assertThat(v13Summary.get("overridden_fields"))
                    .extracting(JsonNode::asString)
                    .containsExactlyInAnyOrder(
                            "mode",
                            "instructions",
                            "pickup_curve.availability_windows",
                            "pickup_curve.allow_emergency_quiet_hours_bypass")
                    .doesNotContain("toolpack");

            // Validation failures must leave chat_settings AND policy_overrides untouched (atomic transaction).
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("update_contact_settings")
                    .arguments(Map.of(
                            "chat_id", 201,
                            "tags", List.of("client"),
                            "availability_windows", List.of("not-a-window")))
                    .build()).isError()).isTrue();
            assertThat(contactSettingsService.getOrDefault(201L).tags()).containsExactly("friend");
            assertThat(policyResolver.resolve(201L, List.of("friend")).availabilityWindows())
                    .extracting(Object::toString)
                    .containsExactly("09:00-11:00", "13:00-17:00");

            // Reject invalid clear_policy_fields enum values (including Dashboard-only and mode) and mutual exclusivity.
            for (String badClear : List.of("toolpack", "model", "mode", "pickup_curve.availability_windows", "unknown")) {
                assertThat(client.callTool(McpSchema.CallToolRequest.builder("update_contact_settings")
                        .arguments(Map.of("chat_id", 201, "clear_policy_fields", List.of(badClear)))
                        .build()).isError()).isTrue();
            }
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("update_contact_settings")
                    .arguments(Map.of(
                            "chat_id", 201,
                            "availability_windows", List.of("10:00-18:00"),
                            "clear_policy_fields", List.of("availability_windows")))
                    .build()).isError()).isTrue();
            assertThat(client.callTool(McpSchema.CallToolRequest.builder("update_contact_settings")
                    .arguments(Map.of(
                            "chat_id", 201,
                            "instructions", List.of("Hi"),
                            "clear_policy_fields", List.of("instructions")))
                    .build()).isError()).isTrue();

            // Clear availability_windows and instructions via clear_policy_fields, preserving Dashboard toolpack override.
            McpSchema.CallToolResult v13Cleared = client.callTool(
                    McpSchema.CallToolRequest.builder("update_contact_settings")
                            .arguments(Map.of(
                                    "chat_id", 201,
                                    "clear_policy_fields", List.of("availability_windows", "instructions")))
                            .build());
            assertThat(v13Cleared.isError()).isFalse();
            JsonNode v13ClearedJson = JSON_MAPPER.readTree(
                    ((McpSchema.TextContent) v13Cleared.content().getFirst()).text());
            assertThat(v13ClearedJson.get("availability_windows"))
                    .extracting(JsonNode::asString)
                    .containsExactly("10:00-23:30");
            assertThat(v13ClearedJson.has("instructions_override")).isFalse();
            assertThat(v13ClearedJson.get("overridden_fields"))
                    .extracting(JsonNode::asString)
                    .containsExactlyInAnyOrder("mode", "pickup_curve.allow_emergency_quiet_hours_bypass");
            assertThat(policyResolver.resolve(201L, List.of("friend")).toolpack()).isEqualTo("client");

            // PolicyCatalogProvider.reload() recomposes config/policies.yaml while preserving SQLite policy_overrides.
            String originalYaml = Files.readString(policyCopy);
            String updatedYaml = originalYaml.replace(
                    "chat_overrides: {}",
                    "chat_overrides:\n  201:\n    stt_model: openai/whisper-large-v3");
            Files.writeString(policyCopy, updatedYaml);
            PolicyCatalogProvider.ReloadResult reloadPreserves = policyCatalogProvider.reload();
            assertThat(reloadPreserves.reloaded()).isTrue();
            assertThat(policyResolver.resolve(201L, List.of("friend")).mode()).isEqualTo(PolicyMode.SHADOW_DRAFT);
            assertThat(policyResolver.resolve(201L, List.of("friend")).toolpack()).isEqualTo("client");
            assertThat(policyResolver.resolve(201L, List.of("friend")).sttModel())
                    .isEqualTo("openai/whisper-large-v3");
        }
    }

    @Test
    void actuatorMetricsRequiresBearerTokenWhileHealthAndInfoRemainPublic() throws Exception {
        HttpClient http = HttpClient.newHttpClient();

        HttpResponse<String> noAuth = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/metrics"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(noAuth.statusCode()).isEqualTo(401);

        HttpResponse<String> badAuth = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/metrics/jvm.memory.used"))
                        .header("Authorization", "Bearer wrong-token")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(badAuth.statusCode()).isEqualTo(401);

        HttpResponse<String> validRoot = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/metrics"))
                        .header("Authorization", "Bearer " + TEST_MCP_TOKEN)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(validRoot.statusCode()).isEqualTo(200);
        assertThat(JSON_MAPPER.readTree(validRoot.body()).has("names")).isTrue();

        HttpResponse<String> validDetail = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/metrics/jvm.memory.used"))
                        .header("Authorization", "Bearer " + TEST_MCP_TOKEN)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(validDetail.statusCode()).isEqualTo(200);

        HttpResponse<String> health = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(health.statusCode()).isEqualTo(200);

        HttpResponse<String> info = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/info"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(info.statusCode()).isEqualTo(200);
    }

    private static void stubDialogMcpSendMessage(String jobId) {
        tgCadenceWireMock.resetAll();
        tgCadenceWireMock.stubFor(post(urlEqualTo("/mcp/dialog"))
                .withRequestBody(containing("\"initialize\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withHeader("Mcp-Session-Id", "sess-1")
                        .withBody("""
                                {"jsonrpc":"2.0","result":{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"tg-cadence","version":"0.1.0"}}}
                                """)));
        tgCadenceWireMock.stubFor(post(urlEqualTo("/mcp/dialog"))
                .withRequestBody(containing("\"notifications/initialized\""))
                .willReturn(aResponse().withStatus(202)));
        tgCadenceWireMock.stubFor(get(urlEqualTo("/mcp/dialog"))
                .willReturn(aResponse().withStatus(405)));
        tgCadenceWireMock.stubFor(delete(urlEqualTo("/mcp/dialog"))
                .willReturn(aResponse().withStatus(200)));
        tgCadenceWireMock.stubFor(post(urlEqualTo("/mcp/dialog"))
                .withRequestBody(containing("\"send_message\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"jsonrpc":"2.0","result":{"content":[{"type":"text","text":"{\\"status\\":\\"queued\\",\\"job_id\\":\\"%s\\",\\"queue_position\\":1}"}],"isError":false}}
                                """.formatted(jobId))));
    }

    private static void stubControlMcpCancelOutboundJobs() {
        tgCadenceWireMock.resetAll();
        tgCadenceWireMock.stubFor(post(urlEqualTo("/mcp"))
                .withRequestBody(containing("\"initialize\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withHeader("Mcp-Session-Id", "ctrl-sess-1")
                        .withBody("""
                                {"jsonrpc":"2.0","result":{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"tg-cadence","version":"0.1.0"}}}
                                """)));
        tgCadenceWireMock.stubFor(post(urlEqualTo("/mcp"))
                .withRequestBody(containing("\"notifications/initialized\""))
                .willReturn(aResponse().withStatus(202)));
        tgCadenceWireMock.stubFor(get(urlEqualTo("/mcp"))
                .willReturn(aResponse().withStatus(405)));
        tgCadenceWireMock.stubFor(delete(urlEqualTo("/mcp"))
                .willReturn(aResponse().withStatus(200)));
        tgCadenceWireMock.stubFor(post(urlEqualTo("/mcp"))
                .withRequestBody(containing("\"cancel_outbound_jobs\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"jsonrpc":"2.0","result":{"content":[{"type":"text","text":"{\\"cancelled_count\\":1,\\"aborted_active\\":false,\\"viewport_closed\\":false}"}],"isError":false}}
                                """)));
    }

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
                // Pass through non-JSON responses.
            }
            return response;
        }
    }
}
