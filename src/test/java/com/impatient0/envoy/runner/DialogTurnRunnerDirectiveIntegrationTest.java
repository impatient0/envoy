package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.LeaveChatResponse;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.mission.MissionService;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.LlmUrgencyClassifier;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.scheduler.SchedulerProperties;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.Mission;
import com.impatient0.envoy.state.MissionRepository;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.SurfacedAbortRepository;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.HermesWebhookProperties;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

class DialogTurnRunnerDirectiveIntegrationTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private MissionRepository missionRepo;
    private DirectiveRepository directiveRepo;
    private CacheSessionStore sessionStore;
    private DialogActorCoordinator coordinator;
    private FakeDialogClient fakeDialog;
    private MutableClock clock;
    private ContactSettingsService contactSettingsService;
    private DialogTurnRunner runner;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("directive-runner.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        missionRepo = stateConfig.missionRepository(jdbi);
        directiveRepo = stateConfig.directiveRepository(jdbi);
        ScheduledWakeRepository wakeRepo = stateConfig.scheduledWakeRepository(jdbi);
        SurfacedAbortRepository abortRepo = stateConfig.surfacedAbortRepository(jdbi);
        ShadowDraftRepository draftRepo = stateConfig.shadowDraftRepository(jdbi);
        TurnTelemetryRepository telemetryRepo = stateConfig.turnTelemetryRepository(jdbi);

        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyResolver policyResolver = PolicyResolver.forStaticCatalog(catalog);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(catalog);

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig orCfg = new LlmProperties.ProviderConfig();
        orCfg.setPreset(LlmPreset.OPENROUTER);
        orCfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        orCfg.setApiKey("test-key");
        orCfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", orCfg);

        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));
        HttpClient httpClient = HttpClient.newHttpClient();

        clock = new MutableClock(Instant.parse("2026-11-28T10:00:00Z"));
        sessionStore = new CacheSessionStore();
        fakeDialog = new FakeDialogClient();
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");

        HermesWebhookClient hermesClient = StateWebhookFixtures.hermesWebhookClient(
                new HermesWebhookProperties(
                        wireMock.baseUrl() + "/webhooks/envoy",
                        "hermes-secret",
                        Duration.ofSeconds(2),
                        Duration.ofSeconds(5),
                        1,
                        Duration.ZERO),
                httpClient,
                JSON_MAPPER,
                clock);

        TgCadenceReadOnlyOperations roOps = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                return new InboxStatusResponse("offline", false, null, List.of(), null);
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new UnsupportedOperationException();
            }
        };

        coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {});
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, catalog, JSON_MAPPER, clock);
        contactSettingsService.updateSettings(6001L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(6002L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(6003L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(6004L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(6005L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(6006L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(6007L, List.of("friend", "shadow"), null, true, null, true, "test");
        SchedulerProperties schedProps = new SchedulerProperties();
        ScheduledWakeService wakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                        schedProps,
                        policyResolver,
                        sessionStore,
                        wakeRepo,
                        coordinator,
                        SchedulerFixtures.focusPacingEngine(catalog),
                        SchedulerFixtures.macroAvailabilityPlanner(catalog, runnerProps),
                        SchedulerFixtures.llmUrgencyClassifier(llmRouter, catalog),
                        new com.impatient0.envoy.mcp.TgCadenceMcpProperties(
                                "http://127.0.0.1:8765", null, null, Duration.ofSeconds(2), Duration.ofSeconds(5)),
                        JSON_MAPPER,
                        clock)
                .contactSettingsService(contactSettingsService)
                .build();

        MissionService missionService = new MissionService(
                missionRepo,
                directiveRepo,
                roOps,
                policyResolver,
                SchedulerFixtures.macroAvailabilityPlanner(catalog, runnerProps),
                wakeService,
                hermesClient,
                contactSettingsService,
                JSON_MAPPER,
                clock);

        runner = RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        shaper,
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> fakeDialog,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Runtime rules.", "Name: Ivan"),
                        sessionStore,
                        ContactMemoryProvider.noop(),
                        (req, client) -> {},
                        (draft, policy, displayName) -> {},
                        directiveRepo,
                        abortRepo,
                        draftRepo,
                        telemetryRepo,
                        runnerProps,
                        JSON_MAPPER,
                        clock)
                .tokenMinter((cid, mode, ttl) -> new MintedDialogTokenResponse(
                        cid,
                        mode,
                        clock.instant().plusSeconds(ttl).getEpochSecond(),
                        "http://127.0.0.1:8765/mcp/dialog",
                        "tok-" + cid + "-" + mode))
                .tgCadenceReadOnly(roOps)
                .directiveOutcomeRecorder(missionService)
                .contactSettingsService(contactSettingsService)
                .build();
    }

    @AfterEach
    void tearDown() {
        if (coordinator != null) {
            coordinator.close();
        }
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void rejectsPrematureOrNonPeerEvidenceAndResolvesOnValidPostDirectivePeerReply() throws Exception {
        long chatId = 6001L;
        Instant directiveCreated = clock.instant();
        long createdSec = directiveCreated.getEpochSecond();

        missionRepo.insert(new Mission(
                "mission-d1",
                "Check Saturday dinner",
                "Explicit confirmation for Saturday 19:00",
                "collect_all",
                null,
                "normal",
                true,
                null,
                "active",
                directiveCreated.plusSeconds(3600),
                null,
                directiveCreated,
                directiveCreated,
                null));
        directiveRepo.insert(StateWebhookFixtures.directive(
                "dir-d1",
                "mission-d1",
                chatId,
                "Alice",
                "Ask Alice if she can join Saturday dinner at 19:00.",
                "Peer explicitly confirms or declines Saturday 19:00",
                "active",
                null,
                null,
                null,
                false,
                directiveCreated.plusSeconds(3600),
                directiveCreated,
                directiveCreated,
                null));

        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withStatus(200)));

        // History contains:
        // #90: old peer message BEFORE directiveCreated
        // #100: daemon outreach message AFTER directiveCreated
        // #101: new peer reply AFTER directiveCreated
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                chatId, "Alice", "alice", "offline", null, false, 1, false, null, null,
                List.of(
                        msg(chatId, 90L, "peer", "hey!", createdSec - 120),
                        msg(chatId, 100L, "daemon", "hey, u down for dinner sat at 7?", createdSec + 10),
                        msg(chatId, 101L, "peer", "yes!! count me in for 7pm", createdSec + 60)),
                false, null, null);

        // Round 1: tries stale pre-directive peer msg #90 -> rejected
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("anti-bias")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("round-2")
                .willReturn(toolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"confirmed\",\"summary\":\"Alice confirmed\",\"evidence_msg_id\":90}")));

        // Round 2: tries daemon msg #100 -> rejected
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("anti-bias")
                .whenScenarioStateIs("round-2")
                .willSetStateTo("round-3")
                .willReturn(toolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"confirmed\",\"summary\":\"Alice confirmed\",\"evidence_msg_id\":100}")));

        // Round 3: provides missing evidence_msg_id -> rejected
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("anti-bias")
                .whenScenarioStateIs("round-3")
                .willSetStateTo("round-4")
                .willReturn(toolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"confirmed\",\"summary\":\"Alice confirmed\"}")));

        // Round 4: cites valid post-directive peer msg #101 (non-terminal!) -> succeeds, turn continues
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("anti-bias")
                .whenScenarioStateIs("round-4")
                .willSetStateTo("round-5")
                .willReturn(toolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"confirmed\",\"summary\":\"Alice confirmed 7pm\",\"evidence_msg_id\":101,\"evidence_quote\":\"yes!! count me in for 7pm\"}")));

        // Round 5: finishes with terminal send_message
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("anti-bias")
                .whenScenarioStateIs("round-5")
                .willReturn(toolCallResponse(
                        "send_message",
                        "{\"bubbles\":[{\"text\":\"awesome, see u then!\"}]}")));

        clock.advance(Duration.ofSeconds(65));
        IncomingBurstWebhookPayload burst = StateWebhookFixtures.incomingBurst(
                "incoming_burst", chatId, "Alice", "alice", 1,
                List.of(new WebhookBurstMessage(
                        101L, "yes!! count me in for 7pm", null, null, null, "2026-11-28T10:01:00Z", false, null)),
                null);
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        Directive resolved = directiveRepo.findById("dir-d1").orElseThrow();
        assertThat(resolved.status()).isEqualTo("confirmed");
        assertThat(resolved.evidenceMsgId()).isEqualTo(101L);
        assertThat(resolved.evidenceQuote()).isEqualTo("yes!! count me in for 7pm");
        assertThat(missionRepo.findById("mission-d1").orElseThrow().status()).isEqualTo("completed");
        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("awesome, see u then!"));

        // Check Block 2 rendered definition_of_done and tools contained record_directive_outcome.
        var llmEvents = wireMock.getAllServeEvents().stream()
                .filter(e -> "/v1/chat/completions".equals(e.getRequest().getUrl()))
                .toList();
        assertThat(llmEvents).hasSize(5);
        JsonNode firstLlmReq = JSON_MAPPER.readTree(llmEvents.getLast().getRequest().getBodyAsString());
        String block2 = firstLlmReq.get("messages").get(0).get("content").get(1).get("text").asString();
        assertThat(block2).contains("definition_of_done: Peer explicitly confirms or declines Saturday 19:00");
        List<String> toolNames = new ArrayList<>();
        for (JsonNode t : firstLlmReq.get("tools")) {
            toolNames.add(t.get("function").get("name").asString());
        }
        assertThat(toolNames).contains("record_directive_outcome").isSorted();

        // Both directive_resolved (notify_on_progress=true) and mission_completed webhooks fired.
        var webhookBodies = wireMock.getAllServeEvents().stream()
                .filter(e -> "/webhooks/envoy".equals(e.getRequest().getUrl()))
                .map(e -> e.getRequest().getBodyAsString())
                .toList();
        assertThat(webhookBodies).hasSize(2);
        assertThat(webhookBodies).anySatisfy(b -> assertThat(b).contains("\"event\":\"directive_resolved\""));
        assertThat(webhookBodies).anySatisfy(b -> assertThat(b).contains("\"event\":\"mission_completed\""));
    }

    @Test
    void allowsNeedsOwnerInputWithoutEvidenceMsgIdAndRendersWrapUpNoticeInBlock2() throws Exception {
        long chatId = 6002L;
        Instant t0 = clock.instant();
        directiveRepo.insert(StateWebhookFixtures.directive(
                "dir-standalone",
                null,
                chatId,
                "Bob",
                "Ask Bob for updated contract",
                "Bob sends PDF or declines",
                "active",
                null,
                null,
                null,
                true,
                null,
                t0,
                t0,
                null));

        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy")).willReturn(aResponse().withStatus(200)));
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                chatId, "Bob", "bob", "offline", null, false, 1, false, null, null,
                List.of(msg(chatId, 200L, "peer", "can you clarify which quarter?", t0.getEpochSecond() + 10)),
                false, null, null);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("owner-input")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("done")
                .willReturn(toolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"needs_owner_input\",\"summary\":\"Bob asked which quarter the contract covers\"}")));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("owner-input")
                .whenScenarioStateIs("done")
                .willReturn(toolCallResponse("noop", "{\"reason\":\"waiting for owner input\"}")));

        IncomingBurstWebhookPayload burst = StateWebhookFixtures.incomingBurst(
                "incoming_burst", chatId, "Bob", "bob", 1,
                List.of(new WebhookBurstMessage(
                        200L, "can you clarify which quarter?", null, null, null, "2026-11-28T10:00:10Z", false, null)),
                null);
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        Directive resolved = directiveRepo.findById("dir-standalone").orElseThrow();
        assertThat(resolved.status()).isEqualTo("needs_owner_input");
        assertThat(resolved.evidenceMsgId()).isNull();

        var llmEvents = wireMock.getAllServeEvents().stream()
                .filter(e -> "/v1/chat/completions".equals(e.getRequest().getUrl()))
                .toList();
        JsonNode req = JSON_MAPPER.readTree(llmEvents.getLast().getRequest().getBodyAsString());
        String block2 = req.get("messages").get(0).get("content").get(1).get("text").asString();
        assertThat(block2).contains("WRAP-UP ONLY");

        var webhooks = wireMock.getAllServeEvents().stream()
                .filter(e -> "/webhooks/envoy".equals(e.getRequest().getUrl()))
                .toList();
        assertThat(webhooks).hasSize(1);
        assertThat(webhooks.getFirst().getRequest().getBodyAsString())
                .contains("\"event\":\"directive_resolved\"")
                .contains("\"status\":\"needs_owner_input\"");
    }

    @Test
    void oneShotDirectiveRequiresExplicitConfirmationAndCommitsOnlyOnWriteOrShadowDraft() throws Exception {
        long chatId = 6003L;
        Instant t0 = clock.instant();
        missionRepo.insert(new Mission(
                "mission-os1", "Let Alice know dinner moved to 20:00", "Send dinner time update",
                "collect_all", null, "normal", true, null, "active", null, null, t0, t0, null));
        directiveRepo.insert(new Directive(
                "dir-os1", "mission-os1", chatId, "Alice",
                "Tell Alice dinner moved to 20:00", "Send dinner time update", true,
                "active", null, null, null, false, false, null, t0, t0, null));

        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy")).willReturn(aResponse().withStatus(200)));

        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                chatId, "Alice", "alice", "offline", null, false, 0, false, null, null,
                List.of(msg(chatId, 300L, "peer", "hey", t0.getEpochSecond() - 30)),
                false, null, null);

        // 0. Plain send_message WITHOUT record_directive_outcome must NOT blindly auto-confirm [ONE-SHOT]
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("one-shot")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("turn-1b-explicit")
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"hey!\"}]}")));

        var unrelatedWake = RunnerFixtures.proactiveWakeTrigger(
                10L, chatId, "mission:mission-os1", "{\"mission_id\":\"mission-os1\",\"one_shot\":true}",
                "http://127.0.0.1:8765/mcp/dialog", "tok-proactive-os1", t0.plusSeconds(900));
        runner.handle(RunnerFixtures.dialogTurnContext(unrelatedWake, List.of(), () -> false));
        assertThat(directiveRepo.findById("dir-os1").orElseThrow().status()).isEqualTo("active");
        assertThat(missionRepo.findById("mission-os1").orElseThrow().status()).isEqualTo("active");

        // 1. Explicit evidence-free record_directive_outcome(status="confirmed") + send_message confirms [ONE-SHOT]
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("one-shot")
                .whenScenarioStateIs("turn-1b-explicit")
                .willSetStateTo("turn-2")
                .willReturn(twoToolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"confirmed\",\"summary\":\"Told Alice dinner moved to 20:00\"}",
                        "send_message",
                        "{\"bubbles\":[{\"text\":\"hey, dinner moved to 20:00 tonight!\"}]}")));

        var proactiveTrigger = RunnerFixtures.proactiveWakeTrigger(
                1L, chatId, "mission:mission-os1", "{\"mission_id\":\"mission-os1\",\"one_shot\":true}",
                "http://127.0.0.1:8765/mcp/dialog", "tok-proactive-os1", t0.plusSeconds(900));
        runner.handle(RunnerFixtures.dialogTurnContext(proactiveTrigger, List.of(), () -> false));

        Directive resolved = directiveRepo.findById("dir-os1").orElseThrow();
        assertThat(resolved.status()).isEqualTo("confirmed");
        assertThat(resolved.outcomeSummary()).isEqualTo("Told Alice dinner moved to 20:00");
        assertThat(resolved.evidenceMsgId()).isNull();
        assertThat(missionRepo.findById("mission-os1").orElseThrow().status()).isEqualTo("completed");

        var webhooks = wireMock.getAllServeEvents().stream()
                .filter(e -> "/webhooks/envoy".equals(e.getRequest().getUrl()))
                .map(e -> e.getRequest().getBodyAsString())
                .toList();
        assertThat(webhooks).hasSize(2);
        assertThat(webhooks).anySatisfy(b -> assertThat(b).contains("\"event\":\"directive_resolved\""));
        assertThat(webhooks).anySatisfy(b -> assertThat(b).contains("\"event\":\"mission_completed\""));

        // 2. Subsequent peer turn must NOT see the resolved one-shot directive in Block 2 (never repeated)
        clock.advance(Duration.ofSeconds(30));
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                chatId, "Alice", "alice", "offline", null, false, 1, false, null, null,
                List.of(
                        msg(chatId, 300L, "peer", "hey", t0.getEpochSecond() - 30),
                        msg(chatId, 301L, "daemon", "hey, dinner moved to 20:00 tonight!", t0.getEpochSecond() + 1),
                        msg(chatId, 302L, "peer", "got it thanks!", t0.getEpochSecond() + 25)),
                false, null, null);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("one-shot")
                .whenScenarioStateIs("turn-2")
                .willReturn(toolCallResponse("noop", "{\"reason\":\"simple ack\"}")));

        IncomingBurstWebhookPayload burst = StateWebhookFixtures.incomingBurst(
                "incoming_burst", chatId, "Alice", "alice", 1,
                List.of(new WebhookBurstMessage(
                        302L, "got it thanks!", null, null, null, "2026-11-28T10:00:25Z", false, null)),
                null);
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        var llmEvents = wireMock.getAllServeEvents().stream()
                .filter(e -> "/v1/chat/completions".equals(e.getRequest().getUrl()))
                .toList();
        assertThat(llmEvents).hasSize(3);
        // WireMock getAllServeEvents returns newest first
        String turn1bBlock2 = JSON_MAPPER.readTree(llmEvents.get(1).getRequest().getBodyAsString())
                .get("messages").get(0).get("content").get(1).get("text").asString();
        String turn2Block2 = JSON_MAPPER.readTree(llmEvents.getFirst().getRequest().getBodyAsString())
                .get("messages").get(0).get("content").get(1).get("text").asString();
        assertThat(turn1bBlock2).contains("[dir-os1] [ONE-SHOT]");
        // ADR 0022 §3: Resolved directive leaves Active Standing Directives and surfaces in Block 2 Recently Completed context.
        assertThat(turn2Block2)
                .doesNotContain("Active Standing Directives")
                .contains("## Recently Completed Owner Directives (Context Only — Already Completed, Do Not Re-Execute)")
                .contains("[dir-os1]")
                .contains("status=confirmed");
    }

    @Test
    void oneShotDirectiveDoesNotCommitOnNoopEscalateOrTakeoverAndCommitsOnReactionOrShadowDraft()
            throws Exception {
        long chatId = 6004L;
        Instant t0 = clock.instant();
        directiveRepo.insert(new Directive(
                "dir-os-guard", null, chatId, "Bob",
                "Tell Bob about schedule", "Send schedule update", true,
                "active", null, null, null, false, false, null, t0, t0, null));

        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                chatId, "Bob", "bob", "offline", null, false, 1, false, null, null,
                List.of(msg(chatId, 400L, "peer", "hey", t0.getEpochSecond() + 1)),
                false, null, null);
        IncomingBurstWebhookPayload burst = StateWebhookFixtures.incomingBurst(
                "incoming_burst", chatId, "Bob", "bob", 1,
                List.of(new WebhookBurstMessage(
                        400L, "hey", null, null, null, "2026-11-28T10:00:01Z", false, null)),
                null);

        // 1. Staged [ONE-SHOT] + noop must NOT confirm
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(twoToolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"confirmed\",\"summary\":\"Done\"}",
                        "noop",
                        "{\"reason\":\"wait\"}")));
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));
        assertThat(directiveRepo.findById("dir-os-guard").orElseThrow().status()).isEqualTo("active");

        // 2. Staged [ONE-SHOT] + escalate_to_owner must NOT confirm
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(twoToolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"confirmed\",\"summary\":\"Done\"}",
                        "escalate_to_owner",
                        "{\"reason\":\"conflict\",\"summary\":\"Bob upset\"}")));
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));
        assertThat(directiveRepo.findById("dir-os-guard").orElseThrow().status()).isEqualTo("active");

        // 3. Staged [ONE-SHOT] + [human_takeover_active] during send_message must NOT confirm
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(twoToolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"confirmed\",\"summary\":\"Done\"}",
                        "send_message",
                        "{\"bubbles\":[{\"text\":\"schedule updated!\"}]}")));
        fakeDialog.nextSendError = TgCadenceToolException.fromToolErrorText(
                "send_message", "[human_takeover_active] owner replied");
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));
        assertThat(directiveRepo.findById("dir-os-guard").orElseThrow().status()).isEqualTo("active");

        // 4. Staged [ONE-SHOT] + [read_only_mode] during send_message must NOT confirm
        fakeDialog.nextSendError = TgCadenceToolException.fromToolErrorText(
                "send_message", "[read_only_mode] connector READ_ONLY_MODE active");
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));
        assertThat(directiveRepo.findById("dir-os-guard").orElseThrow().status()).isEqualTo("active");
        fakeDialog.nextSendError = null;

        // 5. Staged [ONE-SHOT] + send_reaction (non-send_message outbound write) commits cleanly
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(twoToolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"confirmed\",\"summary\":\"Acknowledged Bob with thumbs up\"}",
                        "send_reaction",
                        "{\"msg_id\":400,\"emoji\":\"👍\"}")));
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));
        Directive reactResolved = directiveRepo.findById("dir-os-guard").orElseThrow();
        assertThat(reactResolved.status()).isEqualTo("confirmed");
        assertThat(reactResolved.outcomeSummary()).isEqualTo("Acknowledged Bob with thumbs up");

        // 6. Shadow draft mode: plain save_shadow_draft without record_directive_outcome stays active;
        // explicit record_directive_outcome(confirmed) + save_shadow_draft commits immediately with pending-approval note.
        long shadowChatId = 6007L;
        directiveRepo.insert(new Directive(
                "dir-os-shadow", null, shadowChatId, "Eve",
                "Draft schedule update for Eve", "Draft submitted", true,
                "active", null, null, null, false, false, null, t0, t0, null));
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                shadowChatId, "Eve", "eve", "offline", null, false, 1, false, null, null,
                List.of(msg(shadowChatId, 450L, "peer", "hey", t0.getEpochSecond() + 1)),
                false, null, null);
        IncomingBurstWebhookPayload shadowBurst = StateWebhookFixtures.incomingBurst(
                "incoming_burst", shadowChatId, "Eve", "eve", 1,
                List.of(new WebhookBurstMessage(
                        450L, "hey", null, null, null, "2026-11-28T10:00:01Z", false, null)),
                null);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("save_shadow_draft", "{\"bubbles\":[\"unrelated reply\"]}")));
        runner.handle(RunnerFixtures.dialogTurnContext(shadowChatId, shadowBurst, List.of(shadowBurst), () -> false));
        assertThat(directiveRepo.findById("dir-os-shadow").orElseThrow().status()).isEqualTo("active");

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(twoToolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"confirmed\",\"summary\":\"Drafted schedule update for Eve\"}",
                        "save_shadow_draft",
                        "{\"bubbles\":[\"schedule updated!\"]}")));
        runner.handle(RunnerFixtures.dialogTurnContext(shadowChatId, shadowBurst, List.of(shadowBurst), () -> false));
        Directive shadowResolved = directiveRepo.findById("dir-os-shadow").orElseThrow();
        assertThat(shadowResolved.status()).isEqualTo("confirmed");
        assertThat(shadowResolved.outcomeSummary())
                .startsWith("Drafted schedule update for Eve (shadow_draft=")
                .endsWith(", pending owner approval)");

        // 7. Standard one_shot=false directive still rejects evidence-free confirmed even when paired with send_message
        long normalChatId = 6005L;
        directiveRepo.insert(new Directive(
                "dir-normal", null, normalChatId, "Carol",
                "Ask Carol if Friday works", "Carol confirms Friday", false,
                "active", null, null, null, false, false, null, t0, t0, null));
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                normalChatId, "Carol", "carol", "offline", null, false, 0, false, null, null,
                List.of(msg(normalChatId, 500L, "peer", "hi", t0.getEpochSecond() - 10)),
                false, null, null);
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(twoToolCallResponse(
                        "record_directive_outcome",
                        "{\"status\":\"confirmed\",\"summary\":\"Prematurely confirming\"}",
                        "send_message",
                        "{\"bubbles\":[{\"text\":\"hey, does Friday work?\"}]}")));
        var normalWake = RunnerFixtures.proactiveWakeTrigger(
                2L, normalChatId, "directive:dir-normal", "{\"directive_id\":\"dir-normal\"}",
                "http://127.0.0.1:8765/mcp/dialog", "tok-proactive-normal", t0.plusSeconds(900));
        runner.handle(RunnerFixtures.dialogTurnContext(normalWake, List.of(), () -> false));
        assertThat(directiveRepo.findById("dir-normal").orElseThrow().status()).isEqualTo("active");
        var normalReq = wireMock.getAllServeEvents().getFirst();
        // Verify record_directive_outcome returned an evidence_msg_id error rather than staging/confirming
        assertThat(directiveRepo.findById("dir-normal").orElseThrow().outcomeSummary()).isNull();
        assertThat(normalReq).isNotNull();
    }

    @Test
    void proactiveWakeDefersOnHumanActiveWhenDirectiveActiveAndCancelsOtherwise() throws Exception {
        long chatId = 6010L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");
        Instant t0 = clock.instant();
        directiveRepo.insert(new Directive(
                "dir-defer-1",
                null,
                chatId,
                "Dave",
                "Ask Dave how the event went",
                "Dave replies about the event",
                false,
                "active",
                null,
                null,
                null,
                false,
                false,
                null,
                t0,
                t0,
                null));

        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                chatId, "Dave", "dave", "offline", null, false, 0, true, null, null,
                List.of(msg(chatId, 600L, "peer", "hey", t0.getEpochSecond() - 60)),
                false, null, null);

        // 1. Proactive wake with active directive + humanActiveInChatRecently -> DEFERRED (no LLM call).
        var proactiveTrigger = RunnerFixtures.proactiveWakeTrigger(
                10L, chatId, "directive:dir-defer-1", "{\"directive_id\":\"dir-defer-1\"}",
                "http://127.0.0.1:8765/mcp/dialog", "tok-defer-1", t0.plusSeconds(900));
        DialogTurnContext proactiveCtx = RunnerFixtures.dialogTurnContext(proactiveTrigger, List.of(), () -> false);
        runner.handle(proactiveCtx);
        assertThat(proactiveCtx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.DEFERRED);
        assertThat(wireMock.getAllServeEvents()).isEmpty();

        // 2. Non-proactive DelayedBurstTrigger with active directive + humanActiveInChatRecently -> CANCELLED.
        var burstTrigger = RunnerFixtures.delayedBurstTrigger(
                11L, chatId, "http://127.0.0.1:8765/mcp/dialog", "tok-defer-2", t0.plusSeconds(900),
                List.of(new WebhookBurstMessage(
                        601L, "ping", null, null, null, t0.toString(), false, null)),
                null);
        DialogTurnContext burstCtx = RunnerFixtures.dialogTurnContext(burstTrigger, List.of(), () -> false);
        runner.handle(burstCtx);
        assertThat(burstCtx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);

        // 3. Proactive wake when no active directives remain + humanActiveInChatRecently -> CANCELLED.
        directiveRepo.resolveWithEvidence(
                "dir-defer-1", "cancelled", "Cleared by owner", null, null, t0, t0);
        DialogTurnContext orphanCtx = RunnerFixtures.dialogTurnContext(proactiveTrigger, List.of(), () -> false);
        runner.handle(orphanCtx);
        assertThat(orphanCtx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
    }

    private static MessageRecord msg(long chatId, long msgId, String origin, String text, long ts) {
        return new MessageRecord(
                chatId, msgId, "peer".equals(origin) ? chatId : 1L,
                !"peer".equals(origin), origin, text, null, null, null, ts, null, null, List.of(), ts);
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder twoToolCallResponse(
            String tool1, String args1, String tool2, String args2) {
        String escaped1 = args1.replace("\\", "\\\\").replace("\"", "\\\"");
        String escaped2 = args2.replace("\\", "\\\\").replace("\"", "\\\"");
        return aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {
                          "id": "resp-1",
                          "model": "test-model",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "tool_calls": [
                                {
                                  "id": "call_1",
                                  "type": "function",
                                  "function": { "name": "%s", "arguments": "%s" }
                                },
                                {
                                  "id": "call_2",
                                  "type": "function",
                                  "function": { "name": "%s", "arguments": "%s" }
                                }
                              ]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 500, "completion_tokens": 20 }
                        }
                        """.formatted(tool1, escaped1, tool2, escaped2));
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder toolCallResponse(
            String toolName, String argsJson) {
        String escapedArgs = argsJson.replace("\\", "\\\\").replace("\"", "\\\"");
        return aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {
                          "id": "resp-1",
                          "model": "test-model",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "tool_calls": [{
                                "id": "call_1",
                                "type": "function",
                                "function": { "name": "%s", "arguments": "%s" }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 500, "completion_tokens": 20 }
                        }
                        """.formatted(toolName, escapedArgs));
    }

    private static final class FakeDialogClient implements DialogClient {
        ReadChatResponse nextReadChat;
        RuntimeException nextSendError;
        final List<List<String>> sentBubbles = new ArrayList<>();

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            return nextReadChat;
        }

        @Override
        public SearchChatHistoryResponse searchChatHistory(String query, Integer limit) {
            return new SearchChatHistoryResponse(0L, query, List.of());
        }

        @Override
        public OutboundJobQueuedResponse sendMessage(
                List<OutboundBubble> bubbles,
                Boolean markRead,
                Double patience,
                Double holdInChatSec,
                Double offlineDelaySec,
                Double typingCreditSec,
                Double readingPauseSec,
                Double mediaIngestionSpeed) {
            if (nextSendError != null) {
                RuntimeException err = nextSendError;
                nextSendError = null;
                throw err;
            }
            sentBubbles.add(bubbles.stream().map(OutboundBubble::text).toList());
            return new OutboundJobQueuedResponse("queued", "job-1", 1);
        }

        @Override
        public OutboundJobQueuedResponse sendReaction(
                long msgId,
                String emoji,
                Boolean markRead,
                Double patience,
                Double holdInChatSec,
                Double offlineDelaySec,
                Double readingPauseSec,
                Double mediaIngestionSpeed) {
            return new OutboundJobQueuedResponse("queued", "job-r", 1);
        }

        @Override
        public OutboundJobQueuedResponse sendSticker(
                String stickerId,
                Long replyToMsgId,
                Boolean markRead,
                Double patience,
                Double holdInChatSec,
                Double offlineDelaySec,
                Double readingPauseSec,
                Double mediaIngestionSpeed) {
            return new OutboundJobQueuedResponse("queued", "job-s", 1);
        }

        @Override
        public OutboundJobQueuedResponse editMessage(long msgId, String text) {
            return new OutboundJobQueuedResponse("queued", "job-e", 1);
        }

        @Override
        public OutboundJobQueuedResponse deleteMessage(long msgId) {
            return new OutboundJobQueuedResponse("queued", "job-d", 1);
        }

        @Override
        public OutboundJobQueuedResponse markAsRead(
                long upToMsgId,
                Double holdInChatSec,
                Double offlineDelaySec,
                Boolean startTyping,
                Double typingDelaySec,
                Double mediaIngestionSpeed) {
            return new OutboundJobQueuedResponse("queued", "job-m", 1);
        }

        @Override
        public LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
            return new LeaveChatResponse("closed", 0L, false);
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            return new CancelOutboundJobsResponse("cancelled", 0L, 0, false);
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            return null;
        }

        @Override
        public void close() {}
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
