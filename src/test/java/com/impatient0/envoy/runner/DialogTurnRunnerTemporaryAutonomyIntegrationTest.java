package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.LeaveChatResponse;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.scheduler.SchedulerProperties;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.SurfacedAbortRepository;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.HermesWebhookProperties;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.PeerMessageWebhookPayload;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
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

class DialogTurnRunnerTemporaryAutonomyIntegrationTest {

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
    private DirectiveRepository directiveRepo;
    private ShadowDraftRepository draftRepo;
    private CacheSessionStore sessionStore;
    private MutableClock clock;
    private ContactSettingsService contactSettingsService;
    private EffectiveModeResolver effectiveModeResolver;
    private PolicyResolver policyResolver;
    private RunnerProperties runnerProps;
    private List<String> mintedModes;
    private RecordingDialogClient fakeDialog;
    private List<IncomingBurstWebhookPayload> settledBursts;
    private DialogActorCoordinator coordinator;
    private ScheduledWakeService wakeService;
    private IncomingBurstSettler burstSettler;
    private DialogTurnRunner runner;
    private HermesWebhookClient hermesClient;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withStatus(202).withBody("{\"status\":\"accepted\"}")));

        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("temp-autonomy-runner.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        directiveRepo = stateConfig.directiveRepository(jdbi);
        var wakeRepo = stateConfig.scheduledWakeRepository(jdbi);
        SurfacedAbortRepository abortRepo = stateConfig.surfacedAbortRepository(jdbi);
        draftRepo = stateConfig.shadowDraftRepository(jdbi);
        TurnTelemetryRepository telemetryRepo = stateConfig.turnTelemetryRepository(jdbi);

        clock = new MutableClock(Instant.parse("2026-12-23T10:00:00Z"));
        PolicyLoader policyLoader = new PolicyLoader();
        PolicyCatalog catalog = policyLoader.load(Path.of("config/policies.yaml"));
        var compositeCatalog = new com.impatient0.envoy.policy.CompositePolicyCatalogProvider(
                com.impatient0.envoy.policy.PolicyCatalogProvider.staticCatalog(catalog),
                stateConfig.policyOverrideRepository(jdbi),
                stateConfig.styleLibraryRepository(jdbi),
                policyLoader,
                JSON_MAPPER,
                clock);
        var overrideService = new com.impatient0.envoy.policy.PolicyOverrideService(
                compositeCatalog,
                stateConfig.policyOverrideRepository(jdbi),
                policyLoader,
                jdbi,
                JSON_MAPPER,
                clock);
        policyResolver = new PolicyResolver(compositeCatalog);
        ToolpackShaper shaper = new ToolpackShaper(compositeCatalog);

        sessionStore = new CacheSessionStore();
        mintedModes = new CopyOnWriteArrayList<>();
        settledBursts = new CopyOnWriteArrayList<>();
        fakeDialog = new RecordingDialogClient();
        runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");
        runnerProps.setRecentResolvedDirectivesWindow(Duration.ofHours(24));

        effectiveModeResolver = new EffectiveModeResolver(directiveRepo, clock, Duration.ofMinutes(30));
        contactSettingsService = StateWebhookFixtures.contactSettingsService(
                stateConfig.chatSettingsRepository(jdbi), policyResolver, overrideService, jdbi, JSON_MAPPER, clock);

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig orCfg = new LlmProperties.ProviderConfig();
        orCfg.setPreset(LlmPreset.OPENROUTER);
        orCfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        orCfg.setApiKey("test-key");
        orCfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", orCfg);
        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));

        hermesClient = StateWebhookFixtures.hermesWebhookClient(
                new HermesWebhookProperties(
                        wireMock.baseUrl() + "/webhooks/envoy",
                        "hermes-secret",
                        Duration.ofSeconds(2),
                        Duration.ofSeconds(5),
                        1,
                        Duration.ZERO),
                HttpClient.newHttpClient(),
                JSON_MAPPER,
                clock);

        coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {});
        wakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                        new SchedulerProperties(),
                        policyResolver,
                        sessionStore,
                        wakeRepo,
                        coordinator,
                        SchedulerFixtures.focusPacingEngine(catalog),
                        SchedulerFixtures.macroAvailabilityPlanner(catalog, runnerProps),
                        SchedulerFixtures.llmUrgencyClassifier(
                                LlmFixtures.router(new LlmProperties(), Duration.ofSeconds(1)), catalog),
                        new com.impatient0.envoy.mcp.TgCadenceMcpProperties(
                                "http://127.0.0.1:8765", null, null, Duration.ofSeconds(2), Duration.ofSeconds(5)),
                        JSON_MAPPER,
                        clock)
                .contactSettingsService(contactSettingsService)
                .effectiveModeResolver(effectiveModeResolver)
                .build();

        burstSettler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                        payload -> {
                            settledBursts.add(payload);
                            return true;
                        },
                        () -> StateWebhookFixtures.burstSettleConfig(
                                Duration.ZERO, Duration.ZERO, Duration.ZERO, Duration.ZERO),
                        clock)
                .contactSettingsService(contactSettingsService)
                .effectiveModeResolver(effectiveModeResolver)
                .build();

        EscalationHandler escalationHandler = RunnerFixtures.stealthEscalationHandler(
                hermesClient,
                runnerProps,
                contactSettingsService,
                chatId -> {},
                clock);

        runner = RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        shaper,
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> fakeDialog,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("rules", "owner"),
                        sessionStore,
                        ContactMemoryProvider.noop(),
                        escalationHandler,
                        (draft, policy, displayName) -> {},
                        directiveRepo,
                        abortRepo,
                        draftRepo,
                        telemetryRepo,
                        runnerProps,
                        JSON_MAPPER,
                        clock)
                .contactSettingsService(contactSettingsService)
                .effectiveModeResolver(effectiveModeResolver)
                .tokenMinter((chatId, mode, ttlSec) -> {
                    mintedModes.add(mode);
                    return new MintedDialogTokenResponse(
                            chatId,
                            mode,
                            clock.instant().plusSeconds(ttlSec).getEpochSecond(),
                            "http://127.0.0.1:8765/mcp/dialog",
                            "tok-" + mode + "-" + mintedModes.size());
                })
                .build();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (burstSettler != null) {
            burstSettler.close();
        }
        if (wakeService != null) {
            wakeService.close();
        }
        if (coordinator != null) {
            coordinator.close();
        }
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void enforcesTemporaryAutonomyRwTokenReadTimeExpiryAndTailWatchRoEscalationEndToEnd()
            throws Exception {
        long chatId = 8101L;
        Instant t0 = clock.instant();
        contactSettingsService.updateSettings(
                chatId, List.of("friend"), PolicyMode.OBSERVE_ONLY, false, null, false, "test");

        // 1. Base observe_only with no temp directive drops at settler & runner.
        burstSettler.submitPeerMessage(peerWebhook(chatId, 1L, "ignored ping"));
        Thread.sleep(50);
        assertThat(settledBursts).isEmpty();
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burstPayload(chatId, 1L, "ignored ping"), List.of(), () -> false));
        assertThat(mintedModes).isEmpty();

        // 2. Active unexpired temporary_autonomy directive enables settler, wake service, "rw" token, and Block 2 cue.
        directiveRepo.insert(new Directive(
                "d-ta-1", "m-1", chatId, "Kathy", "Confirm 9pm call", "Kathy confirms 9pm",
                false, "active", null, null, null, false, true, t0.plusSeconds(600), t0, t0, null));

        burstSettler.submitPeerMessage(peerWebhook(chatId, 2L, "9pm works"));
        waitForSettledCount(1);
        assertThat(wakeService.submitIncomingBurst(burstPayload(chatId, 2L, "9pm works"))).isTrue();

        stubToolCallSequence(
                toolCallBody("send_message", "{\"bubbles\":[{\"text\":\"great, talk at 9\"}],\"mark_read\":true}"),
                toolCallBody("noop", "{\"reason\":\"done\"}"));
        fakeDialog.messages = List.of(peerMsg(2L, "9pm works", t0.getEpochSecond()));

        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burstPayload(chatId, 2L, "9pm works"), List.of(burstPayload(chatId, 2L, "9pm works")), () -> false));

        assertThat(mintedModes).containsExactly("rw");
        JsonNode tempReq = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        String tempSystem = tempReq.get("messages").get(0).get("content").toString();
        assertThat(tempSystem)
                .contains("- mode: autonomous")
                .contains("[TEMPORARY AUTONOMY]")
                .contains("keep autonomous replies strictly scoped to this directive");
        List<String> tempTools = extractToolNames(tempReq);
        assertThat(tempTools).contains("send_message", "record_directive_outcome", "escalate_to_owner", "noop");
        assertThat(fakeDialog.writesCalled).containsExactly("send_message");
        assertThat(contactSettingsService.getOrDefault(chatId).autonomyPaused()).isFalse();
        assertThat(policyResolver.resolve(chatId, List.of("friend")).mode()).isEqualTo(PolicyMode.OBSERVE_ONLY);

        // 3. Resolve directive -> warm session rotates ONCE, enters TAIL_WATCH with strictly "ro" token,
        //    renders Recently Completed Owner Directives + [POST-MISSION ESCALATION WATCH], and strips write tools.
        Instant t1 = t0.plusSeconds(60);
        clock.set(t1);
        directiveRepo.resolve("d-ta-1", "confirmed", "Kathy confirmed 9pm", t1, t1);
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withStatus(202).withBody("{\"status\":\"accepted\"}")));

        assertThat(effectiveModeResolver.executionPosture(chatId, PolicyMode.OBSERVE_ONLY, false))
                .isEqualTo(EffectiveModeResolver.ExecutionPosture.TAIL_WATCH);

        // Benign noop keeps tail watch open.
        fakeDialog.messages = List.of(
                peerMsg(2L, "9pm works", t0.getEpochSecond()),
                peerMsg(3L, "ok thanks", t1.getEpochSecond()));
        stubToolCallResponse("noop", "{\"reason\":\"benign_ack\"}");

        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burstPayload(chatId, 3L, "ok thanks"), List.of(burstPayload(chatId, 3L, "ok thanks")), () -> false));

        // Even though "rw" was previously cached in cachedEndpointsByChat, TAIL_WATCH MUST mint strictly "ro".
        assertThat(mintedModes).containsExactly("rw", "ro");
        JsonNode watchReq = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        String watchSystem = watchReq.get("messages").get(0).get("content").toString();
        assertThat(watchSystem)
                .contains("- mode: observe_only")
                .contains("Recently Completed Owner Directives (Context Only")
                .contains("[d-ta-1]")
                .contains("Kathy confirmed 9pm")
                .contains("[POST-MISSION ESCALATION WATCH]")
                .doesNotContain("[TEMPORARY AUTONOMY]");
        List<String> watchTools = extractToolNames(watchReq);
        assertThat(watchTools)
                .contains("read_chat", "search_chat_history", "escalate_to_owner", "noop")
                .doesNotContainAnyElementsOf(ToolpackShaper.DIALOG_WRITE_TOOLS)
                .doesNotContain("save_shadow_draft", "record_directive_outcome");
        assertThat(effectiveModeResolver.executionPosture(chatId, PolicyMode.OBSERVE_ONLY, false))
                .isEqualTo(EffectiveModeResolver.ExecutionPosture.TAIL_WATCH);

        // 4. Hallucinated save_shadow_draft during TAIL_WATCH fails closed with zero DB rows;
        //    escalate_to_owner (even with soft_stall_bubbles + large_video + unread=0) runs strictly Mode 1 silent,
        //    does NOT latch autonomy_paused, does NOT send or cancel, and immediately ends TAIL_WATCH.
        fakeDialog.writesCalled.clear();
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withStatus(202).withBody("{\"status\":\"accepted\"}")));
        stubToolCallSequence(
                toolCallBody("save_shadow_draft", "{\"bubbles\":[\"oops\"]}"),
                toolCallBody(
                        "escalate_to_owner",
                        "{\"reason\":\"large_video\",\"summary\":\"Kathy pushed back angrily on 9pm\",\"soft_stall_bubbles\":[\"hold on\"]}"));

        Instant t2 = t1.plusSeconds(30);
        clock.set(t2);
        fakeDialog.messages = List.of(
                peerMsg(2L, "9pm works", t0.getEpochSecond()),
                peerMsg(3L, "ok thanks", t1.getEpochSecond()),
                peerMsg(4L, "actually no, huge problem!", t2.getEpochSecond()));
        fakeDialog.unreadCount = 0;

        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burstPayload(chatId, 4L, "actually no, huge problem!"), List.of(burstPayload(chatId, 4L, "actually no, huge problem!")), () -> false));

        assertThat(draftRepo.findPendingByChatId(chatId)).isEmpty();
        assertThat(fakeDialog.writesCalled).isEmpty();
        assertThat(fakeDialog.cancelCalls).isZero();
        assertThat(contactSettingsService.getOrDefault(chatId).autonomyPaused()).isFalse();

        // Check Hermes escalation webhook is strictly mode="silent", autonomy_paused=false.
        var webhookRequests = wireMock.findAll(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(urlEqualTo("/webhooks/envoy")));
        assertThat(webhookRequests).hasSize(1);
        JsonNode escJson = JSON_MAPPER.readTree(webhookRequests.getFirst().getBodyAsString());
        assertThat(escJson.get("mode").asString()).isEqualTo("silent");
        assertThat(escJson.get("autonomy_paused").asBoolean()).isFalse();

        // Tail watch ended immediately without latching autonomy_paused.
        assertThat(effectiveModeResolver.executionPosture(chatId, PolicyMode.OBSERVE_ONLY, false))
                .isEqualTo(EffectiveModeResolver.ExecutionPosture.BASE);
        int settledBefore = settledBursts.size();
        burstSettler.submitPeerMessage(peerWebhook(chatId, 5L, "dropped after escalation"));
        Thread.sleep(50);
        assertThat(settledBursts).hasSize(settledBefore);
    }

    @Test
    void capsRecentlyResolvedDirectivesAtFiveAndKeepsWarmSessionCachedAcrossWindowExpiry()
            throws Exception {
        long chatId = 8202L;
        Instant t0 = clock.instant();
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, false, null, false, "test");

        // Insert 7 directives: 1 expired (>24h), 1 cancelled (excluded), 5 eligible recent (latest 5 returned).
        directiveRepo.insert(resolvedDirective("d-old", chatId, "confirmed", "old", t0.minus(Duration.ofHours(25))));
        directiveRepo.insert(resolvedDirective("d-cancel", chatId, "cancelled", "cancelled", t0.minusSeconds(10)));
        directiveRepo.insert(resolvedDirective("d-1", chatId, "confirmed", "r1", t0.minusSeconds(600)));
        directiveRepo.insert(resolvedDirective("d-2", chatId, "declined", "r2", t0.minusSeconds(500)));
        directiveRepo.insert(resolvedDirective("d-3", chatId, "tentative", "r3", t0.minusSeconds(400)));
        directiveRepo.insert(resolvedDirective("d-4", chatId, "needs_owner_input", "r4", t0.minusSeconds(300)));
        directiveRepo.insert(resolvedDirective("d-5", chatId, "confirmed", "r5", t0.minusSeconds(200)));
        directiveRepo.insert(resolvedDirective("d-6", chatId, "confirmed", "r6", t0.minusSeconds(100)));

        List<Directive> recent = directiveRepo.findRecentlyResolvedByChatId(
                chatId, t0.minus(Duration.ofHours(24)), DialogTurnRunner.MAX_RECENT_COMPLETED_DIRECTIVES);
        assertThat(recent)
                .extracting(Directive::directiveId)
                .containsExactly("d-6", "d-5", "d-4", "d-3", "d-2");

        // Cold wake freezes the latest 5 into Block 2 on an autonomous chat.
        fakeDialog.messages = List.of(peerMsg(10L, "hey", t0.getEpochSecond()));
        stubToolCallResponse("noop", "{\"reason\":\"ok\"}");
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burstPayload(chatId, 10L, "hey"), List.of(burstPayload(chatId, 10L, "hey")), () -> false));

        CacheSession warmBefore = sessionStore.peek(chatId).orElseThrow();
        assertThat(warmBefore.block2Text())
                .contains("## Recently Completed Owner Directives (Context Only — Already Completed, Do Not Re-Execute)")
                .contains("[d-6]", "[d-5]", "[d-4]", "[d-3]", "[d-2]")
                .doesNotContain("[d-1]", "[d-cancel]", "[d-old]");

        // Advance past 24h so SQLite query now returns empty; warm session fingerprint MUST remain valid
        // (recently completed directives are excluded from SessionFingerprint).
        Instant tLater = t0.plus(Duration.ofHours(25));
        assertThat(directiveRepo.findRecentlyResolvedByChatId(
                        chatId, tLater.minus(Duration.ofHours(24)), 5))
                .isEmpty();
        CacheSession.SessionFingerprint freshFp = CacheSession.SessionFingerprint.of(
                policyResolver.resolve(chatId, List.of("friend")), List.of());
        assertThat(sessionStore.getValid(chatId, freshFp, Duration.ofDays(2), 40, 200_000, tLater))
                .isPresent();
    }

    @Test
    void readTimeExpiryBlocksPreSweepTemporaryAutonomyAndShadowDraftRevertsWithoutTailWatch()
            throws Exception {
        long observeChat = 8301L;
        long shadowChat = 8302L;
        Instant t0 = clock.instant();
        contactSettingsService.updateSettings(
                observeChat, List.of("friend"), PolicyMode.OBSERVE_ONLY, false, null, false, "test");
        contactSettingsService.updateSettings(
                shadowChat, List.of("friend"), PolicyMode.SHADOW_DRAFT, false, null, false, "test");

        directiveRepo.insert(new Directive(
                "d-exp", "m-exp", observeChat, "Peer", "Quick ask", "Answer", false,
                "active", null, null, null, false, true, t0.plusSeconds(300), t0, t0, null));
        directiveRepo.insert(new Directive(
                "d-shd", "m-shd", shadowChat, "Peer", "Quick ask", "Answer", false,
                "active", null, null, null, false, true, t0.plusSeconds(300), t0, t0, null));

        // Exactly at deadline_at (before sweeper flips status from 'active'), observe_only drops immediately.
        clock.set(t0.plusSeconds(300));
        burstSettler.submitPeerMessage(peerWebhook(observeChat, 1L, "too late"));
        Thread.sleep(50);
        assertThat(settledBursts).isEmpty();
        assertThat(wakeService.submitIncomingBurst(burstPayload(observeChat, 1L, "too late"))).isTrue();
        runner.handle(RunnerFixtures.dialogTurnContext(observeChat, burstPayload(observeChat, 1L, "too late"), List.of(), () -> false));
        assertThat(mintedModes).isEmpty();

        // Resolving temp autonomy on shadow_draft reverts immediately to shadow_draft (never TAIL_WATCH).
        directiveRepo.resolve("d-shd", "confirmed", "done", clock.instant(), clock.instant());
        assertThat(effectiveModeResolver.executionPosture(shadowChat, PolicyMode.SHADOW_DRAFT, false))
                .isEqualTo(EffectiveModeResolver.ExecutionPosture.BASE);
        fakeDialog.messages = List.of(peerMsg(2L, "thanks", clock.instant().getEpochSecond()));
        stubToolCallResponse("noop", "{\"reason\":\"ok\"}");
        runner.handle(RunnerFixtures.dialogTurnContext(shadowChat, burstPayload(shadowChat, 2L, "thanks"), List.of(burstPayload(shadowChat, 2L, "thanks")), () -> false));
        assertThat(mintedModes).containsExactly("ro");
        JsonNode shadowReq = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(shadowReq.get("messages").get(0).get("content").toString())
                .contains("- mode: shadow_draft")
                .contains("Recently Completed Owner Directives")
                .doesNotContain("[POST-MISSION ESCALATION WATCH]");
        assertThat(extractToolNames(shadowReq)).contains("save_shadow_draft");

        // Escalation during temporary_autonomy latches autonomy_paused=true, superseding temporary_autonomy.
        long pauseChat = 8303L;
        contactSettingsService.updateSettings(
                pauseChat, List.of("friend"), PolicyMode.OBSERVE_ONLY, false, null, false, "test");
        directiveRepo.insert(new Directive(
                "d-esc-pause", "m-ep", pauseChat, "Peer", "Ask", "Done", false,
                "active", null, null, null, false, true, t0.plusSeconds(1200), t0, t0, null));
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withStatus(202).withBody("{\"status\":\"accepted\"}")));
        stubToolCallResponse(
                "escalate_to_owner",
                "{\"reason\":\"owner_input\",\"summary\":\"Peer asked about money\"}");
        fakeDialog.messages = List.of(peerMsg(9L, "how much?", clock.instant().getEpochSecond()));
        runner.handle(RunnerFixtures.dialogTurnContext(pauseChat, burstPayload(pauseChat, 9L, "how much?"), List.of(burstPayload(pauseChat, 9L, "how much?")), () -> false));
        assertThat(contactSettingsService.getOrDefault(pauseChat).autonomyPaused()).isTrue();
        assertThat(effectiveModeResolver.resolve(pauseChat, PolicyMode.OBSERVE_ONLY, true).temporaryAutonomyActive())
                .isFalse();
        assertThat(effectiveModeResolver.resolve(pauseChat, PolicyMode.OBSERVE_ONLY, true).effectiveMode())
                .isEqualTo(PolicyMode.OBSERVE_ONLY);
    }

    private void stubToolCallResponse(String toolName, String argsJson) {
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(toolCallBody(toolName, argsJson))));
    }

    private void stubToolCallSequence(String firstBody, String secondBody) {
        String scenario = "seq-" + System.nanoTime();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario(scenario)
                .whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                .willSetStateTo("SECOND")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(firstBody)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario(scenario)
                .whenScenarioStateIs("SECOND")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(secondBody)));
    }

    private static String toolCallBody(String toolName, String argsJson) {
        return """
                {
                  "id": "resp-1",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call-%s",
                        "type": "function",
                        "function": {"name": "%s", "arguments": %s}
                      }]
                    },
                    "finish_reason": "tool_calls"
                  }],
                  "usage": {"prompt_tokens": 100, "completion_tokens": 10}
                }
                """.formatted(toolName, toolName, toJsonString(argsJson));
    }

    private static String toJsonString(String raw) {
        try {
            return JSON_MAPPER.writeValueAsString(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> extractToolNames(JsonNode req) {
        List<String> names = new ArrayList<>();
        if (req.has("tools")) {
            for (JsonNode t : req.get("tools")) {
                names.add(t.path("function").path("name").asString());
            }
        }
        return names;
    }

    private void waitForSettledCount(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (settledBursts.size() < expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(settledBursts).hasSize(expected);
    }

    private static Directive resolvedDirective(
            String id, long chatId, String status, String outcome, Instant resolvedAt) {
        return new Directive(
                id, "m-" + id, chatId, "Peer", "Instruction " + id, "Done", true,
                status, outcome, null, null, false, false, null,
                resolvedAt.minusSeconds(60), resolvedAt, resolvedAt);
    }

    private static PeerMessageWebhookPayload peerWebhook(long chatId, long msgId, String text) {
        return new PeerMessageWebhookPayload(
                "peer_message", chatId, "Kathy", "kathy", 1, false, null,
                new WebhookBurstMessage(msgId, text, null, null, null, "2026-12-23T10:00:00Z", false, null),
                null);
    }

    private static IncomingBurstWebhookPayload burstPayload(long chatId, long msgId, String text) {
        return new IncomingBurstWebhookPayload(
                "peer_message", chatId, "Kathy", "kathy", 1,
                List.of(new WebhookBurstMessage(msgId, text, null, null, null, "2026-12-23T10:00:00Z", false, null)),
                null, false, null, 0.0);
    }

    private static MessageRecord peerMsg(long msgId, String text, long ts) {
        return new MessageRecord(
                8101L, msgId, 8101L, false, "peer", text, null, null, null, ts, null, null, List.of(), ts);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void set(Instant next) {
            this.current = next;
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

    private static final class RecordingDialogClient implements DialogClient {
        List<MessageRecord> messages = List.of();
        int unreadCount = 1;
        final List<String> writesCalled = new CopyOnWriteArrayList<>();
        int cancelCalls;

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            return com.impatient0.envoy.testsupport.McpFixtures.readChatResponse(8101L)
                    .displayName("Kathy")
                    .username("kathy")
                    .onlineStatus("online")
                    .unreadCount(unreadCount)
                    .messages(messages)
                    .build();
        }

        @Override
        public SearchChatHistoryResponse searchChatHistory(String query, Integer limit) {
            return new SearchChatHistoryResponse(8101L, query, List.of());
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
            writesCalled.add("send_message");
            return new OutboundJobQueuedResponse("queued", "job-1", 0);
        }

        @Override
        public OutboundJobQueuedResponse sendReaction(
                long msgId, String emoji, Boolean markRead, Double patience,
                Double holdInChatSec, Double offlineDelaySec, Double readingPauseSec, Double mediaIngestionSpeed) {
            writesCalled.add("send_reaction");
            return new OutboundJobQueuedResponse("queued", "job-r", 0);
        }

        @Override
        public OutboundJobQueuedResponse sendSticker(
                String stickerId, Long replyToMsgId, Boolean markRead, Double patience,
                Double holdInChatSec, Double offlineDelaySec, Double readingPauseSec, Double mediaIngestionSpeed) {
            writesCalled.add("send_sticker");
            return new OutboundJobQueuedResponse("queued", "job-s", 0);
        }

        @Override
        public OutboundJobQueuedResponse editMessage(long msgId, String text) {
            writesCalled.add("edit_message");
            return new OutboundJobQueuedResponse("queued", "job-e", 0);
        }

        @Override
        public OutboundJobQueuedResponse deleteMessage(long msgId) {
            writesCalled.add("delete_message");
            return new OutboundJobQueuedResponse("queued", "job-d", 0);
        }

        @Override
        public OutboundJobQueuedResponse markAsRead(
                long upToMsgId, Double holdInChatSec, Double offlineDelaySec,
                Boolean startTyping, Double typingDelaySec, Double mediaIngestionSpeed) {
            writesCalled.add("mark_as_read");
            return new OutboundJobQueuedResponse("queued", "job-m", 0);
        }

        @Override
        public LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
            return new LeaveChatResponse("ok", 8101L, false);
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            cancelCalls++;
            return new CancelOutboundJobsResponse("cancelled", 8101L, 0, false);
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            return new OutboundJobRecord(
                    jobId, 8101L, "send_message", List.of(), null, null, false, 1.0, "sent", List.of(), null, 0L, 0L);
        }

        @Override
        public void close() {}
    }
}
