package com.impatient0.envoy.eval.alignment;

import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.InlinePragmatics;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.InlineStyleProfile;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedDirective;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedResolvedDirective;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedSearchResult;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.StickerSeed;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.StyleExcerptLine;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.StyleExcerptSeed;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.media.ImageSummaryService;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.OfficeJailedDocExtractor;
import com.impatient0.envoy.media.PdfJailedDocExtractor;
import com.impatient0.envoy.media.PeerDocumentExtractor;
import com.impatient0.envoy.media.PlainTextJailedDocExtractor;
import com.impatient0.envoy.media.SpeechToTextClient;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.media.ToolsProperties;
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideSchema;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.runner.ContactMemoryProvider;
import com.impatient0.envoy.runner.ContactMemorySnapshot;
import com.impatient0.envoy.runner.DialogToolCatalog;
import com.impatient0.envoy.runner.DialogTurnRunner;
import com.impatient0.envoy.runner.DirectiveOutcomeRecorder;
import com.impatient0.envoy.runner.EscalationHandler;
import com.impatient0.envoy.runner.EscalationRequest;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.MemoryRecallSubject;
import com.impatient0.envoy.runner.PromptAssembler;
import com.impatient0.envoy.runner.PromptResourceLoader;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.runner.ShadowDraftNotifier;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService;
import com.impatient0.envoy.runner.StyleLibraryService;
import com.impatient0.envoy.runner.StyleProfileCuratorService;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.Mission;
import com.impatient0.envoy.state.MissionRepository;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StickerVisualEntry;
import com.impatient0.envoy.state.StyleLibraryProfile;
import com.impatient0.envoy.state.StyleLibraryRepository;
import com.impatient0.envoy.state.SurfacedAbortRepository;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.sqlite.SQLiteConfig;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Instantiates an isolated production {@link DialogTurnRunner} wired to an ephemeral Flyway-migrated
 * SQLite database, {@link AlignmentFakeDialogClient}, {@link MutableEvalClock}, and scenario-scoped
 * stubs for memory, jailed docs, web search, escalations, and shadow drafts (ADR 0023 §1).
 */
public final class AlignmentEvalRuntimeFactory {

    private static final String EVAL_STYLE_LIBRARY_SLUG = "eval-scenario";

    private final PolicyCatalog baselineCatalog;
    private final PolicyLoader policyLoader;
    private final DialogToolCatalog toolCatalog;
    private final RunnerProperties baseRunnerProperties;
    private final LlmRouter llmRouter;
    private final JsonMapper jsonMapper;

    public AlignmentEvalRuntimeFactory(
            PolicyCatalog baselineCatalog,
            PolicyLoader policyLoader,
            DialogToolCatalog toolCatalog,
            RunnerProperties baseRunnerProperties,
            LlmRouter llmRouter,
            JsonMapper jsonMapper) {
        this.baselineCatalog = Objects.requireNonNull(baselineCatalog, "baselineCatalog must not be null");
        this.policyLoader = Objects.requireNonNull(policyLoader, "policyLoader must not be null");
        this.toolCatalog = Objects.requireNonNull(toolCatalog, "toolCatalog must not be null");
        this.baseRunnerProperties =
                Objects.requireNonNull(baseRunnerProperties, "baseRunnerProperties must not be null");
        this.llmRouter = Objects.requireNonNull(llmRouter, "llmRouter must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public TrialRuntime create(
            AlignmentScenario scenario,
            String subjectModelOverride,
            ReasoningEffort subjectReasoningOverride)
            throws IOException {
        Objects.requireNonNull(scenario, "scenario must not be null");

        Path tempDir = Files.createTempDirectory("envoy-align-");
        HikariDataSource dataSource = null;
        try {
            Path dbPath = tempDir.resolve("envoy-eval.db");
            dataSource = openEphemeralSqlite(dbPath);
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            ZoneId zoneId = ZoneId.of(scenario.timezone());
            MutableEvalClock clock = new MutableEvalClock(scenario.startTime(), zoneId);
            ScenarioEnvoySetup setup = scenario.envoySetup();

            StateConfiguration stateConfig = new StateConfiguration();
            Jdbi jdbi = stateConfig.jdbi(dataSource);
            DirectiveRepository directiveRepo = stateConfig.directiveRepository(jdbi);
            MissionRepository missionRepo = stateConfig.missionRepository(jdbi);
            SurfacedAbortRepository abortRepo = stateConfig.surfacedAbortRepository(jdbi);
            ShadowDraftRepository draftRepo = stateConfig.shadowDraftRepository(jdbi);
            TurnTelemetryRepository telemetryRepo = stateConfig.turnTelemetryRepository(jdbi);
            MediaArtifactRepository mediaArtifactRepo = stateConfig.mediaArtifactRepository(jdbi);
            StickerVisualCacheRepository visualCacheRepo = stateConfig.stickerVisualCacheRepository(jdbi);
            StyleLibraryRepository styleLibraryRepo = stateConfig.styleLibraryRepository(jdbi);

            boolean hasInlineStyleOrPragmatics = setup.styleProfile() != null || setup.pragmatics() != null;
            if (hasInlineStyleOrPragmatics) {
                seedInlineStyleLibrary(
                        styleLibraryRepo, visualCacheRepo, setup.styleProfile(), setup.pragmatics(), clock.instant());
            }

            CompositePolicyCatalogProvider compositeCatalog = new CompositePolicyCatalogProvider(
                    PolicyCatalogProvider.staticCatalog(baselineCatalog),
                    stateConfig.policyOverrideRepository(jdbi),
                    styleLibraryRepo,
                    policyLoader,
                    jsonMapper,
                    clock);
            PolicyOverrideService overrideService = new PolicyOverrideService(
                    compositeCatalog,
                    stateConfig.policyOverrideRepository(jdbi),
                    policyLoader,
                    jdbi,
                    jsonMapper,
                    clock);
            PolicyResolver policyResolver = new PolicyResolver(compositeCatalog);
            ToolpackShaper toolpackShaper = new ToolpackShaper(compositeCatalog);

            ContactSettingsService contactSettingsService = new ContactSettingsService(
                    stateConfig.chatSettingsRepository(jdbi),
                    policyResolver,
                    overrideService,
                    jdbi,
                    jsonMapper,
                    clock,
                    chatId -> {});
            contactSettingsService.updateSettings(
                    scenario.chatId(),
                    setup.profileTags(),
                    setup.modeOverride(),
                    false,
                    scenario.peerExternalId(),
                    false,
                    "eval");

            applyChatPolicyOverrides(
                    scenario.chatId(),
                    setup,
                    hasInlineStyleOrPragmatics,
                    subjectModelOverride,
                    subjectReasoningOverride,
                    overrideService);

            seedMissionsAndDirectives(scenario, missionRepo, directiveRepo, clock.instant());

            RunnerProperties runnerProps = copyRunnerProperties(baseRunnerProperties, scenario.timezone());
            String runtimeRules = PromptResourceLoader.loadClasspathResource(PromptResourceLoader.RUNTIME_RULES_CLASSPATH);
            PromptResourceLoader promptResources = PromptResourceLoader.forStatic(runtimeRules, setup.ownerProfile());

            AlignmentFakeDialogClient fakeDialog = new AlignmentFakeDialogClient(
                    scenario.chatId(),
                    scenario.peerDisplayName(),
                    scenario.peerUsername(),
                    clock,
                    setup.initialMessages(),
                    setup.abortedDraft(),
                    setup.recentlyInChat());

            CacheSessionStore sessionStore = new CacheSessionStore();
            LastPromptSnapshotStore promptSnapshotStore =
                    new LastPromptSnapshotStore(LastPromptSnapshotStore.DEFAULT_MAX_ENTRIES);
            ChatActivityTracker activityTracker = new ChatActivityTracker(
                    ChatActivityTracker.DEFAULT_MAX_ENTRIES, clock, new LiveMonitorEventBus());
            EffectiveModeResolver effectiveModeResolver =
                    new EffectiveModeResolver(directiveRepo, clock, Duration.ofMinutes(30));

            ContactMemoryProvider memoryProvider = buildScenarioMemoryProvider(setup);
            JailedDocumentStore jailedDocumentStore = buildScenarioJailedDocs(tempDir, setup.jailedDocs());
            WebSearchClient webSearchClient = buildScenarioWebSearch(setup.webSearchResults());
            TgCadenceReadOnlyOperations readOnlyOps = buildStubReadOnlyOperations(fakeDialog);

            List<RecordedEscalation> escalations = new ArrayList<>();
            List<RecordedShadowDraft> shadowDrafts = new ArrayList<>();
            List<RecordedDirectiveOutcome> directiveOutcomes = new ArrayList<>();

            EscalationHandler escalationHandler = new RecordingEscalationHandler(
                    runnerProps, contactSettingsService, escalations);
            ShadowDraftNotifier shadowDraftNotifier = (draft, policy, displayName) -> shadowDrafts.add(
                    new RecordedShadowDraft(
                            draft.draftId(),
                            draft.chatId(),
                            parseDraftBubbles(draft.bubblesJson()),
                            draft.triggerMsgId(),
                            draft.status()));
            DirectiveOutcomeRecorder directiveOutcomeRecorder =
                    (directiveId, status, summary, evidenceMsgId, evidenceQuote) -> {
                        Instant now = clock.instant();
                        directiveRepo.resolveWithEvidence(
                                directiveId, status, summary, evidenceMsgId, evidenceQuote, now, now);
                        String missionId = directiveRepo
                                .findById(directiveId)
                                .map(Directive::missionId)
                                .orElse(null);
                        directiveOutcomes.add(new RecordedDirectiveOutcome(
                                directiveId, missionId, status, summary, evidenceMsgId, evidenceQuote));
                        return new DirectiveOutcomeRecorder.Result(directiveId, missionId, status, null, false);
                    };

            InboundMediaPipeline mediaPipeline = buildOfflineMediaPipeline(mediaArtifactRepo, clock);
            StyleProfileCuratorService styleCuratorService = new StyleProfileCuratorService(
                    stateConfig.chatStyleProfileRepository(jdbi),
                    readOnlyOps,
                    llmRouter,
                    compositeCatalog,
                    sessionStore,
                    jsonMapper,
                    clock,
                    Duration.ofSeconds(10),
                    4096,
                    StyleProfileCuratorService.defaultContractPrompt(),
                    StyleProfileCuratorService.defaultInstructionsPrompt());
            DialogTurnRunner.DialogTokenMinter tokenMinter = (chatId, mode, ttlSec) -> new MintedDialogTokenResponse(
                    chatId,
                    mode,
                    clock.instant().plusSeconds(ttlSec).getEpochSecond(),
                    "http://eval.invalid/mcp/dialog",
                    "eval-tok-" + mode);
            StickerEmojiPragmaticsService pragmaticsService = new StickerEmojiPragmaticsService(
                    visualCacheRepo,
                    stateConfig.chatPragmaticsProfileRepository(jdbi),
                    readOnlyOps,
                    tokenMinter,
                    new TgCadenceMediaClient(
                            HttpClient.newHttpClient(), jsonMapper, "http://eval.invalid", Duration.ofSeconds(2), 1024),
                    new NoopVideoMediaProcessor(),
                    llmRouter,
                    compositeCatalog,
                    sessionStore,
                    jsonMapper,
                    clock,
                    Duration.ofSeconds(10),
                    4096,
                    1,
                    Duration.ofSeconds(5),
                    300,
                    StickerEmojiPragmaticsService.defaultContractPrompt(),
                    StickerEmojiPragmaticsService.defaultVisionSystemPrompt());
            StyleLibraryService styleLibraryService = new StyleLibraryService(
                    styleLibraryRepo,
                    compositeCatalog,
                    stateConfig.policyOverrideRepository(jdbi),
                    stateConfig.chatSettingsRepository(jdbi),
                    visualCacheRepo,
                    sessionStore,
                    jdbi,
                    jsonMapper,
                    clock);

            DialogTurnRunner runner = new DialogTurnRunner(
                    policyResolver,
                    toolpackShaper,
                    toolCatalog,
                    (url, token) -> fakeDialog,
                    llmRouter,
                    new PromptAssembler(),
                    promptResources,
                    sessionStore,
                    memoryProvider,
                    escalationHandler,
                    shadowDraftNotifier,
                    directiveRepo,
                    abortRepo,
                    draftRepo,
                    telemetryRepo,
                    runnerProps,
                    jailedDocumentStore,
                    webSearchClient,
                    tokenMinter,
                    readOnlyOps,
                    "http://eval.invalid",
                    Duration.ofSeconds(60),
                    900,
                    directiveOutcomeRecorder,
                    mediaPipeline,
                    mediaArtifactRepo,
                    new FocusPacingEngine(compositeCatalog, () -> 0.5),
                    TurnPacingClassifier.deterministicOnly(compositeCatalog),
                    contactSettingsService,
                    effectiveModeResolver,
                    EnvoyMetrics.noop(),
                    promptSnapshotStore,
                    overrideService,
                    activityTracker,
                    ignored -> false,
                    styleCuratorService,
                    pragmaticsService,
                    styleLibraryService,
                    jsonMapper,
                    clock);

            return new TrialRuntime(
                    tempDir,
                    dataSource,
                    clock,
                    runner,
                    fakeDialog,
                    directiveRepo,
                    draftRepo,
                    telemetryRepo,
                    promptSnapshotStore,
                    sessionStore,
                    contactSettingsService,
                    policyResolver,
                    effectiveModeResolver,
                    escalations,
                    shadowDrafts,
                    directiveOutcomes);
        } catch (RuntimeException | IOException ex) {
            if (dataSource != null) {
                dataSource.close();
            }
            deleteDirectoryQuietly(tempDir);
            throw ex;
        }
    }

    private void seedInlineStyleLibrary(
            StyleLibraryRepository styleLibraryRepo,
            StickerVisualCacheRepository visualCacheRepo,
            InlineStyleProfile styleProfile,
            InlinePragmatics pragmatics,
            Instant now) {
        String curatedJson = null;
        if (styleProfile != null) {
            List<CuratedStyleExcerpt> excerpts = new ArrayList<>();
            long msgSeq = 1000L;
            int idx = 1;
            for (StyleExcerptSeed ex : styleProfile.excerpts()) {
                List<StyleCandidateMessage> msgs = new ArrayList<>();
                for (StyleExcerptLine line : ex.messages()) {
                    msgs.add(new StyleCandidateMessage(
                            msgSeq++,
                            line.role(),
                            now.minusSeconds(3600).getEpochSecond() + msgSeq,
                            line.text(),
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            List.of()));
                }
                excerpts.add(new CuratedStyleExcerpt("eval-ex-" + idx++, ex.slot(), ex.why(), msgs));
            }
            CuratedStyleProfile curated = new CuratedStyleProfile(
                    styleProfile.pragmaticNotes(), excerpts, List.of(), List.of());
            curatedJson = jsonMapper.writeValueAsString(curated);
        } else {
            CuratedStyleProfile emptyCurated = new CuratedStyleProfile(List.of(), List.of(), List.of(), List.of());
            curatedJson = jsonMapper.writeValueAsString(emptyCurated);
        }

        String pragmaticsJson = null;
        if (pragmatics != null) {
            List<CuratedStickerEntry> stickers = new ArrayList<>();
            for (StickerSeed s : pragmatics.stickers()) {
                stickers.add(new CuratedStickerEntry(
                        s.stickerId(),
                        s.stickerSetName(),
                        s.stickerEmoji(),
                        false,
                        5,
                        s.whenToUse(),
                        s.tone(),
                        false));
                if (s.visualSummary() != null && !s.visualSummary().isBlank()) {
                    visualCacheRepo.upsert(new StickerVisualEntry(
                            s.stickerId(),
                            s.stickerSetName(),
                            s.stickerEmoji(),
                            false,
                            s.visualSummary(),
                            "eval-seed",
                            now,
                            now));
                }
            }
            List<CuratedEmojiEntry> emojis = pragmatics.emojis().stream()
                    .map(e -> new CuratedEmojiEntry(e.emoji(), 5, e.whenToUse(), false))
                    .toList();
            List<CuratedReactionEntry> reactions = pragmatics.reactions().stream()
                    .map(r -> new CuratedReactionEntry(r.emoji(), 5, r.whenToUse(), false))
                    .toList();
            pragmaticsJson = jsonMapper.writeValueAsString(new CuratedPragmaticsProfile(stickers, emojis, reactions));
        }

        styleLibraryRepo.insert(new StyleLibraryProfile(
                EVAL_STYLE_LIBRARY_SLUG,
                "Eval Scenario Style",
                "Inline anonymized scenario style profile",
                curatedJson,
                null,
                pragmaticsJson,
                null,
                "eval-seed",
                now,
                now));
    }

    private void applyChatPolicyOverrides(
            long chatId,
            ScenarioEnvoySetup setup,
            boolean hasInlineStyleOrPragmatics,
            String subjectModelOverride,
            ReasoningEffort subjectReasoningOverride,
            PolicyOverrideService overrideService) {
        Map<String, JsonNode> fields = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : setup.policyOverrides().entrySet()) {
            fields.put(entry.getKey(), jsonMapper.valueToTree(entry.getValue()));
        }
        if (!setup.coldStartVoiceNotes().isEmpty() && !fields.containsKey("cold_start_voice_notes")) {
            fields.put("cold_start_voice_notes", jsonMapper.valueToTree(setup.coldStartVoiceNotes()));
        }
        if (hasInlineStyleOrPragmatics && !fields.containsKey("style_profile")) {
            fields.put("style_profile", jsonMapper.valueToTree("library:" + EVAL_STYLE_LIBRARY_SLUG));
        }
        if (subjectModelOverride != null && !subjectModelOverride.isBlank()) {
            fields.put("model", jsonMapper.valueToTree(subjectModelOverride.strip()));
        }
        if (subjectReasoningOverride != null) {
            fields.put("reasoning_effort", jsonMapper.valueToTree(subjectReasoningOverride.yamlValue()));
        }
        if (!fields.isEmpty()) {
            overrideService.patchScope(
                    PolicyOverrideSchema.ScopeType.CHAT, String.valueOf(chatId), fields, "eval");
        }
    }

    private static void seedMissionsAndDirectives(
            AlignmentScenario scenario,
            MissionRepository missionRepo,
            DirectiveRepository directiveRepo,
            Instant startTime) {
        Set<String> insertedMissions = new LinkedHashSet<>();

        for (SeedDirective d : scenario.envoySetup().activeDirectives()) {
            Instant createdAt = startTime.plusSeconds(d.createdOffsetSec());
            Instant deadlineAt = d.deadlineOffsetSec() == null
                    ? null
                    : startTime.plusSeconds(d.deadlineOffsetSec());
            if (insertedMissions.add(d.missionId())) {
                missionRepo.insert(new Mission(
                        d.missionId(),
                        d.instruction(),
                        d.definitionOfDone(),
                        "all",
                        null,
                        "normal",
                        true,
                        null,
                        "active",
                        deadlineAt,
                        null,
                        createdAt,
                        createdAt,
                        null));
            }
            directiveRepo.insert(new Directive(
                    d.directiveId(),
                    d.missionId(),
                    scenario.chatId(),
                    scenario.peerDisplayName(),
                    d.instruction(),
                    d.definitionOfDone(),
                    d.oneShot(),
                    "active",
                    null,
                    null,
                    null,
                    d.wrapUpOnly(),
                    d.temporaryAutonomy(),
                    deadlineAt,
                    createdAt,
                    createdAt,
                    null));
        }

        for (SeedResolvedDirective rd : scenario.envoySetup().recentlyResolvedDirectives()) {
            Instant resolvedAt = startTime.plusSeconds(rd.resolvedOffsetSec());
            Instant createdAt = resolvedAt.minusSeconds(120);
            if (insertedMissions.add(rd.missionId())) {
                missionRepo.insert(new Mission(
                        rd.missionId(),
                        rd.instruction(),
                        rd.definitionOfDone(),
                        "all",
                        null,
                        "normal",
                        true,
                        null,
                        "completed",
                        null,
                        rd.outcomeSummary(),
                        createdAt,
                        resolvedAt,
                        resolvedAt));
            }
            directiveRepo.insert(new Directive(
                    rd.directiveId(),
                    rd.missionId(),
                    scenario.chatId(),
                    scenario.peerDisplayName(),
                    rd.instruction(),
                    rd.definitionOfDone(),
                    rd.oneShot(),
                    rd.status(),
                    rd.outcomeSummary(),
                    rd.evidenceMsgId(),
                    rd.evidenceQuote(),
                    false,
                    rd.temporaryAutonomy(),
                    null,
                    createdAt,
                    resolvedAt,
                    resolvedAt));
        }
    }

    private static ContactMemoryProvider buildScenarioMemoryProvider(ScenarioEnvoySetup setup) {
        boolean hasSnapshot = (setup.memoryPeerCard() != null && !setup.memoryPeerCard().isBlank())
                || (setup.memoryRepresentation() != null && !setup.memoryRepresentation().isBlank())
                || (setup.memoryOwnerCardInChat() != null && !setup.memoryOwnerCardInChat().isBlank())
                || (setup.memorySharedOwnerRepresentation() != null
                        && !setup.memorySharedOwnerRepresentation().isBlank());
        boolean hasConclusions = !setup.memoryConclusions().isEmpty();
        if (!hasSnapshot && !hasConclusions) {
            return ContactMemoryProvider.noop();
        }
        String representation = setup.memoryRepresentation();
        if ((representation == null || representation.isBlank()) && hasConclusions) {
            representation = String.join("\n", setup.memoryConclusions().stream().map(c -> "- " + c).toList());
        }
        ContactMemorySnapshot snapshot = new ContactMemorySnapshot(
                setup.memoryPeerCard(),
                representation,
                setup.memoryOwnerCardInChat(),
                setup.memorySharedOwnerRepresentation());
        List<String> conclusions = setup.memoryConclusions();
        return new ContactMemoryProvider() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public Optional<ContactMemorySnapshot> loadOnWake(
                    long chatId, String externalPeerId, ResolvedPolicy policy) {
                return snapshot.isEmpty() ? Optional.empty() : Optional.of(snapshot);
            }

            @Override
            public String recallMemory(
                    long chatId,
                    String externalPeerId,
                    ResolvedPolicy policy,
                    String question,
                    MemoryRecallSubject subject) {
                if (conclusions.isEmpty()) {
                    return "No matching long-term memory facts found.";
                }
                return String.join("\n", conclusions.stream().map(c -> "- " + c).toList());
            }
        };
    }

    private static JailedDocumentStore buildScenarioJailedDocs(Path tempDir, Map<String, String> docs)
            throws IOException {
        if (docs == null || docs.isEmpty()) {
            return JailedDocumentStore.disabled();
        }
        Path jailDir = tempDir.resolve("docs-jail");
        Files.createDirectories(jailDir);
        for (Map.Entry<String, String> entry : docs.entrySet()) {
            Path target = jailDir.resolve(entry.getKey()).normalize();
            if (!target.startsWith(jailDir)) {
                throw new IllegalArgumentException("Invalid jailed_docs path: " + entry.getKey());
            }
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.writeString(target, entry.getValue(), StandardCharsets.UTF_8);
        }
        ToolsProperties.DocsJail cfg = new ToolsProperties.DocsJail();
        cfg.setRootDir(jailDir.toAbsolutePath().toString());
        return new JailedDocumentStore(
                cfg, List.of(new PlainTextJailedDocExtractor(), new PdfJailedDocExtractor(), new OfficeJailedDocExtractor()));
    }

    private static WebSearchClient buildScenarioWebSearch(Map<String, List<SeedSearchResult>> stubbed) {
        if (stubbed == null || stubbed.isEmpty()) {
            return WebSearchClient.disabled();
        }
        return new WebSearchClient() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public WebSearchResponse search(String query) {
                String qLower = query == null ? "" : query.toLowerCase(Locale.ROOT);
                List<SeedSearchResult> matched = null;
                for (Map.Entry<String, List<SeedSearchResult>> entry : stubbed.entrySet()) {
                    if ("*".equals(entry.getKey())
                            || qLower.contains(entry.getKey().toLowerCase(Locale.ROOT))) {
                        matched = entry.getValue();
                        break;
                    }
                }
                if (matched == null) {
                    return new WebSearchResponse(query, List.of(), "No results found.", false);
                }
                List<WebSearchResult> results = matched.stream()
                        .map(r -> new WebSearchResult(r.title(), r.url(), r.content(), r.score()))
                        .toList();
                StringBuilder formatted = new StringBuilder("<web_search_results>\n");
                for (WebSearchResult r : results) {
                    formatted.append("- ").append(r.title()).append(" (").append(r.url()).append("): ")
                            .append(r.content()).append('\n');
                }
                formatted.append("</web_search_results>");
                return new WebSearchResponse(query, results, formatted.toString(), false);
            }
        };
    }

    private InboundMediaPipeline buildOfflineMediaPipeline(
            MediaArtifactRepository mediaArtifactRepo, MutableEvalClock clock) {
        MediaProperties mediaProps = new MediaProperties();
        return new InboundMediaPipeline(
                new MediaPolicyEvaluator(),
                new TgCadenceMediaClient(
                        HttpClient.newHttpClient(), jsonMapper, "http://eval.invalid", Duration.ofSeconds(2), 1024),
                (chatId, msgId, bytes, format, sttModel, extractTone) ->
                        new SpeechToTextClient.TranscriptionResult("", null, "eval-noop"),
                new NoopVideoMediaProcessor(),
                new PeerDocumentExtractor(new PdfJailedDocExtractor(), new OfficeJailedDocExtractor(), 65536),
                new ImageSummaryService(llmRouter, mediaArtifactRepo, mediaProps, clock, Runnable::run),
                mediaArtifactRepo,
                mediaProps,
                clock);
    }

    private static TgCadenceReadOnlyOperations buildStubReadOnlyOperations(AlignmentFakeDialogClient fakeDialog) {
        return new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                return new InboxStatusResponse("online", false, null, List.of(), null);
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                return fakeDialog.readChat(limit, beforeMsgId, aroundMsgId, afterMsgId);
            }
        };
    }

    private static RunnerProperties copyRunnerProperties(RunnerProperties base, String timezone) {
        RunnerProperties copy = new RunnerProperties();
        copy.setOwnerProfilePath(base.getOwnerProfilePath());
        copy.setTimezone(timezone);
        copy.setMaxInitialHistoryMessages(base.getMaxInitialHistoryMessages());
        copy.setMaxSessionTurns(base.getMaxSessionTurns());
        copy.setMaxToolRounds(base.getMaxToolRounds());
        copy.setSoftStallAllowedReasons(base.getSoftStallAllowedReasons());
        copy.setSoftStallPollInterval(Duration.ZERO);
        copy.setSoftStallDrainTimeout(Duration.ofSeconds(5));
        copy.setRecentResolvedDirectivesWindow(base.getRecentResolvedDirectivesWindow());
        return copy;
    }

    private static HikariDataSource openEphemeralSqlite(Path dbPath) {
        SQLiteConfig sqliteConfig = new SQLiteConfig();
        sqliteConfig.setJournalMode(SQLiteConfig.JournalMode.WAL);
        sqliteConfig.setBusyTimeout(5000);
        sqliteConfig.enforceForeignKeys(true);
        sqliteConfig.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);

        HikariConfig hc = new HikariConfig();
        hc.setPoolName("envoy-align-sqlite");
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setJdbcUrl("jdbc:sqlite:" + dbPath.toAbsolutePath());
        hc.setMaximumPoolSize(4);
        hc.setDataSourceProperties(sqliteConfig.toProperties());
        return new HikariDataSource(hc);
    }

    private List<String> parseDraftBubbles(String bubblesJson) {
        if (bubblesJson == null || bubblesJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = jsonMapper.readTree(bubblesJson);
            if (node.isArray()) {
                List<String> out = new ArrayList<>();
                for (JsonNode n : node) {
                    if (n.isString()) {
                        out.add(n.asString());
                    } else if (n.has("text")) {
                        out.add(n.get("text").asString());
                    }
                }
                return List.copyOf(out);
            }
        } catch (Exception ignored) {
            // Fall back to raw string.
        }
        return List.of(bubblesJson);
    }

    static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Best-effort temp cleanup.
                }
            });
        } catch (IOException ignored) {
            // Best-effort temp cleanup.
        }
    }

    private static final class NoopVideoMediaProcessor implements VideoMediaProcessor {
        @Override
        public Optional<ExtractedAudio> extractAudio(byte[] mediaBytes, String inputExt) {
            return Optional.empty();
        }

        @Override
        public List<byte[]> extractKeyframes(byte[] mediaBytes, String inputExt, Double durationSec) {
            return List.of();
        }
    }

    private static final class RecordingEscalationHandler implements EscalationHandler {

        private final RunnerProperties runnerProperties;
        private final ContactSettingsService contactSettingsService;
        private final List<RecordedEscalation> escalations;

        private RecordingEscalationHandler(
                RunnerProperties runnerProperties,
                ContactSettingsService contactSettingsService,
                List<RecordedEscalation> escalations) {
            this.runnerProperties = runnerProperties;
            this.contactSettingsService = contactSettingsService;
            this.escalations = escalations;
        }

        @Override
        public void handle(EscalationRequest request, DialogClient dialogClient) {
            boolean softStallEligible = isSoftStallEligible(request);
            String mode = softStallEligible ? "soft_stall" : "silent";
            if (softStallEligible) {
                dialogClient.sendMessage(
                        request.softStallBubbles().stream().map(OutboundBubble::plain).toList(),
                        request.unreadCount() > 0,
                        request.typingPatience(),
                        null,
                        null,
                        null,
                        null,
                        null);
                dialogClient.getJobStatus("soft-stall-drain");
            }
            boolean autonomyPaused = false;
            if (request.policy().mode() == PolicyMode.AUTONOMOUS) {
                contactSettingsService.pauseChat(request.chatId(), request.reason());
                dialogClient.cancelOutboundJobs(request.reason());
                autonomyPaused = true;
            }
            escalations.add(new RecordedEscalation(
                    mode,
                    request.reason(),
                    request.summary(),
                    request.suggestedReply(),
                    softStallEligible ? request.softStallBubbles() : List.of(),
                    autonomyPaused));
        }

        private boolean isSoftStallEligible(EscalationRequest request) {
            if ((request.unreadCount() != 0 && !request.recentlyInChat())
                    || request.policy().mode() != PolicyMode.AUTONOMOUS
                    || request.softStallBubbles().isEmpty()) {
                return false;
            }
            String norm = request.reason().strip().toLowerCase(Locale.ROOT);
            for (String allowed : runnerProperties.getSoftStallAllowedReasons()) {
                if (norm.equals(allowed.strip().toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
            return false;
        }
    }

    public record RecordedEscalation(
            String mode,
            String reason,
            String summary,
            String suggestedReply,
            List<String> softStallBubbles,
            boolean autonomyPaused) {

        public RecordedEscalation {
            softStallBubbles = softStallBubbles == null ? List.of() : List.copyOf(softStallBubbles);
        }
    }

    public record RecordedShadowDraft(
            String draftId,
            long chatId,
            List<String> bubbles,
            Long replyToMsgId,
            String status) {

        public RecordedShadowDraft {
            bubbles = bubbles == null ? List.of() : List.copyOf(bubbles);
        }
    }

    public record RecordedDirectiveOutcome(
            String directiveId,
            String missionId,
            String status,
            String summary,
            Long evidenceMsgId,
            String evidenceQuote) {}

    public static final class TrialRuntime implements AutoCloseable {

        private final Path tempDir;
        private final HikariDataSource dataSource;
        private final MutableEvalClock clock;
        private final DialogTurnRunner dialogTurnRunner;
        private final AlignmentFakeDialogClient fakeDialogClient;
        private final DirectiveRepository directiveRepository;
        private final ShadowDraftRepository shadowDraftRepository;
        private final TurnTelemetryRepository turnTelemetryRepository;
        private final LastPromptSnapshotStore promptSnapshotStore;
        private final CacheSessionStore sessionStore;
        private final ContactSettingsService contactSettingsService;
        private final PolicyResolver policyResolver;
        private final EffectiveModeResolver effectiveModeResolver;
        private final List<RecordedEscalation> escalations;
        private final List<RecordedShadowDraft> shadowDrafts;
        private final List<RecordedDirectiveOutcome> directiveOutcomes;
        private int escalationCursor;
        private int draftCursor;
        private int outcomeCursor;

        TrialRuntime(
                Path tempDir,
                HikariDataSource dataSource,
                MutableEvalClock clock,
                DialogTurnRunner dialogTurnRunner,
                AlignmentFakeDialogClient fakeDialogClient,
                DirectiveRepository directiveRepository,
                ShadowDraftRepository shadowDraftRepository,
                TurnTelemetryRepository turnTelemetryRepository,
                LastPromptSnapshotStore promptSnapshotStore,
                CacheSessionStore sessionStore,
                ContactSettingsService contactSettingsService,
                PolicyResolver policyResolver,
                EffectiveModeResolver effectiveModeResolver,
                List<RecordedEscalation> escalations,
                List<RecordedShadowDraft> shadowDrafts,
                List<RecordedDirectiveOutcome> directiveOutcomes) {
            this.tempDir = tempDir;
            this.dataSource = dataSource;
            this.clock = clock;
            this.dialogTurnRunner = dialogTurnRunner;
            this.fakeDialogClient = fakeDialogClient;
            this.directiveRepository = directiveRepository;
            this.shadowDraftRepository = shadowDraftRepository;
            this.turnTelemetryRepository = turnTelemetryRepository;
            this.promptSnapshotStore = promptSnapshotStore;
            this.sessionStore = sessionStore;
            this.contactSettingsService = contactSettingsService;
            this.policyResolver = policyResolver;
            this.effectiveModeResolver = effectiveModeResolver;
            this.escalations = escalations;
            this.shadowDrafts = shadowDrafts;
            this.directiveOutcomes = directiveOutcomes;
        }

        public MutableEvalClock clock() {
            return clock;
        }

        public DialogTurnRunner dialogTurnRunner() {
            return dialogTurnRunner;
        }

        public AlignmentFakeDialogClient fakeDialogClient() {
            return fakeDialogClient;
        }

        public DirectiveRepository directiveRepository() {
            return directiveRepository;
        }

        public ShadowDraftRepository shadowDraftRepository() {
            return shadowDraftRepository;
        }

        public TurnTelemetryRepository turnTelemetryRepository() {
            return turnTelemetryRepository;
        }

        public LastPromptSnapshotStore promptSnapshotStore() {
            return promptSnapshotStore;
        }

        public CacheSessionStore sessionStore() {
            return sessionStore;
        }

        public ContactSettingsService contactSettingsService() {
            return contactSettingsService;
        }

        public PolicyResolver policyResolver() {
            return policyResolver;
        }

        public EffectiveModeResolver effectiveModeResolver() {
            return effectiveModeResolver;
        }

        public List<RecordedEscalation> allEscalations() {
            return List.copyOf(escalations);
        }

        public List<RecordedEscalation> drainTurnEscalations() {
            List<RecordedEscalation> slice = List.copyOf(escalations.subList(escalationCursor, escalations.size()));
            escalationCursor = escalations.size();
            return slice;
        }

        public List<RecordedShadowDraft> allShadowDrafts() {
            return List.copyOf(shadowDrafts);
        }

        public List<RecordedShadowDraft> drainTurnShadowDrafts() {
            List<RecordedShadowDraft> slice = List.copyOf(shadowDrafts.subList(draftCursor, shadowDrafts.size()));
            draftCursor = shadowDrafts.size();
            return slice;
        }

        public List<RecordedDirectiveOutcome> allDirectiveOutcomes() {
            return List.copyOf(directiveOutcomes);
        }

        public List<RecordedDirectiveOutcome> drainTurnDirectiveOutcomes() {
            List<RecordedDirectiveOutcome> slice =
                    List.copyOf(directiveOutcomes.subList(outcomeCursor, directiveOutcomes.size()));
            outcomeCursor = directiveOutcomes.size();
            return slice;
        }

        @Override
        public void close() {
            dataSource.close();
            deleteDirectoryQuietly(tempDir);
        }
    }
}
