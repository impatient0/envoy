package com.impatient0.envoy.runner;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmToolCall;
import com.impatient0.envoy.llm.LlmToolDefinition;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.llm.PromptBlock;
import com.impatient0.envoy.llm.ResolvedLlmRoute;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.mcp.WritePolicyReason;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.JailedDocumentException;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.media.WebSearchException;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.EarlyReadMode;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.SurfacedAbortRepository;
import com.impatient0.envoy.state.TurnTelemetry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.HermesWebhookEvent;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongPredicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Core M2.1 per-dialog turn runner executing the 4-block session-pinned prompt loop over isolated
 * {@code /mcp/dialog} clients (ADR 0002, ADR 0003, ADR 0004).
 */
public final class DialogTurnRunner implements TurnHandler {

    public static final int MAX_WRITES_PER_TURN = 10;
    static final Double BRIDGE_HOLD_IN_CHAT_SEC = 5.0;
    private static final Logger log = LoggerFactory.getLogger(DialogTurnRunner.class);
    private static final Set<String> VALID_DIRECTIVE_STATUSES =
            Set.of("confirmed", "declined", "tentative", "needs_owner_input");
    private static final Set<String> EXCLUSIVE_CONTROL_TERMINALS =
            Set.of("escalate_to_owner", "noop", "save_shadow_draft");
    private static final Set<String> ACTIVE_OUTBOUND_WRITE_JOB_TYPES =
            Set.of("send_message", "send_sticker", "send_reaction", "edit_message", "delete_message");
    private static final String HUMAN_TAKEOVER_JOB_STATUS = "aborted_human_takeover";
    private static final Set<String> TERMINAL_OUTBOUND_JOB_STATUSES = Set.of(
            "sent",
            "completed",
            HUMAN_TAKEOVER_JOB_STATUS,
            "aborted_new_message",
            "cancelled",
            "failed");

    private final PolicyResolver policyResolver;
    private final ToolpackShaper toolpackShaper;
    private final DialogToolCatalog toolCatalog;
    private final DialogClientOpener dialogClientOpener;
    private final LlmRouter llmRouter;
    private final PromptAssembler promptAssembler;
    private final PromptResourceLoader promptResources;
    private final CacheSessionStore sessionStore;
    private final ContactMemoryProvider memoryProvider;
    private final EscalationHandler escalationHandler;
    private final ShadowDraftNotifier shadowDraftNotifier;
    private final DirectiveRepository directiveRepository;
    private final SurfacedAbortRepository surfacedAbortRepository;
    private final ShadowDraftRepository shadowDraftRepository;
    private final TurnTelemetryRepository turnTelemetryRepository;
    private final RunnerProperties runnerProperties;
    private final JailedDocumentStore jailedDocumentStore;
    private final WebSearchClient webSearchClient;
    private final DialogTokenMinter tokenMinter;
    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final String defaultDialogMcpBaseUrl;
    private final Duration tokenRefreshMargin;
    private final int tokenTtlSec;
    private final DirectiveOutcomeRecorder directiveOutcomeRecorder;
    private final InboundMediaPipeline inboundMediaPipeline;
    private final MediaArtifactRepository mediaArtifactRepository;
    private final FocusPacingEngine focusPacingEngine;
    private final TurnPacingClassifier turnPacingClassifier;
    private final ContactSettingsService contactSettingsService;
    private final EnvoyMetrics metrics;
    private final LastPromptSnapshotStore promptSnapshotStore;
    private final PolicyOverrideService policyOverrideService;
    private final ChatActivityTracker activityTracker;
    private final LongPredicate pendingBurstChecker;
    private final StyleProfileCuratorService styleCuratorService;
    private final StickerEmojiPragmaticsService pragmaticsService;
    private final ConcurrentHashMap<Long, Instant> lastVisibleActionByChat = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CachedDialogEndpoint> cachedEndpointsByChat = new ConcurrentHashMap<>();
    private final JsonMapper jsonMapper;
    private final Clock clock;

    /**
     * Functional seam for minting scoped single-chat {@code /mcp/dialog} tokens ({@code "ro"} or {@code "rw"};
     * Cadence Protocol v1.2 §4.1, ADR 0006 §1).
     */
    @FunctionalInterface
    public interface DialogTokenMinter {
        MintedDialogTokenResponse mintDialogToken(long chatId, String mode, int ttlSec);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                JailedDocumentStore.disabled(),
                WebSearchClient.disabled(),
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                null,
                null,
                "http://127.0.0.1:8765",
                Duration.ofSeconds(60),
                900,
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                tokenMinter,
                tgCadenceReadOnly,
                defaultDialogMcpBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                null,
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                tokenMinter,
                tgCadenceReadOnly,
                defaultDialogMcpBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                directiveOutcomeRecorder,
                InboundMediaPipeline.metadataOnly(new MediaPolicyEvaluator(), new MediaProperties(), clock),
                null,
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            InboundMediaPipeline inboundMediaPipeline,
            MediaArtifactRepository mediaArtifactRepository,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                tokenMinter,
                tgCadenceReadOnly,
                defaultDialogMcpBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                directiveOutcomeRecorder,
                inboundMediaPipeline,
                mediaArtifactRepository,
                null,
                null,
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            InboundMediaPipeline inboundMediaPipeline,
            MediaArtifactRepository mediaArtifactRepository,
            FocusPacingEngine focusPacingEngine,
            TurnPacingClassifier turnPacingClassifier,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                tokenMinter,
                tgCadenceReadOnly,
                defaultDialogMcpBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                directiveOutcomeRecorder,
                inboundMediaPipeline,
                mediaArtifactRepository,
                focusPacingEngine,
                turnPacingClassifier,
                null,
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            InboundMediaPipeline inboundMediaPipeline,
            MediaArtifactRepository mediaArtifactRepository,
            FocusPacingEngine focusPacingEngine,
            TurnPacingClassifier turnPacingClassifier,
            ContactSettingsService contactSettingsService,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                tokenMinter,
                tgCadenceReadOnly,
                defaultDialogMcpBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                directiveOutcomeRecorder,
                inboundMediaPipeline,
                mediaArtifactRepository,
                focusPacingEngine,
                turnPacingClassifier,
                contactSettingsService,
                EnvoyMetrics.noop(),
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            InboundMediaPipeline inboundMediaPipeline,
            MediaArtifactRepository mediaArtifactRepository,
            FocusPacingEngine focusPacingEngine,
            TurnPacingClassifier turnPacingClassifier,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                tokenMinter,
                tgCadenceReadOnly,
                defaultDialogMcpBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                directiveOutcomeRecorder,
                inboundMediaPipeline,
                mediaArtifactRepository,
                focusPacingEngine,
                turnPacingClassifier,
                contactSettingsService,
                metrics,
                null,
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            InboundMediaPipeline inboundMediaPipeline,
            MediaArtifactRepository mediaArtifactRepository,
            FocusPacingEngine focusPacingEngine,
            TurnPacingClassifier turnPacingClassifier,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LastPromptSnapshotStore promptSnapshotStore,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                tokenMinter,
                tgCadenceReadOnly,
                defaultDialogMcpBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                directiveOutcomeRecorder,
                inboundMediaPipeline,
                mediaArtifactRepository,
                focusPacingEngine,
                turnPacingClassifier,
                contactSettingsService,
                metrics,
                promptSnapshotStore,
                null,
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            InboundMediaPipeline inboundMediaPipeline,
            MediaArtifactRepository mediaArtifactRepository,
            FocusPacingEngine focusPacingEngine,
            TurnPacingClassifier turnPacingClassifier,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LastPromptSnapshotStore promptSnapshotStore,
            PolicyOverrideService policyOverrideService,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                tokenMinter,
                tgCadenceReadOnly,
                defaultDialogMcpBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                directiveOutcomeRecorder,
                inboundMediaPipeline,
                mediaArtifactRepository,
                focusPacingEngine,
                turnPacingClassifier,
                contactSettingsService,
                metrics,
                promptSnapshotStore,
                policyOverrideService,
                null,
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            InboundMediaPipeline inboundMediaPipeline,
            MediaArtifactRepository mediaArtifactRepository,
            FocusPacingEngine focusPacingEngine,
            TurnPacingClassifier turnPacingClassifier,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LastPromptSnapshotStore promptSnapshotStore,
            PolicyOverrideService policyOverrideService,
            ChatActivityTracker activityTracker,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                tokenMinter,
                tgCadenceReadOnly,
                defaultDialogMcpBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                directiveOutcomeRecorder,
                inboundMediaPipeline,
                mediaArtifactRepository,
                focusPacingEngine,
                turnPacingClassifier,
                contactSettingsService,
                metrics,
                promptSnapshotStore,
                policyOverrideService,
                activityTracker,
                null,
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            InboundMediaPipeline inboundMediaPipeline,
            MediaArtifactRepository mediaArtifactRepository,
            FocusPacingEngine focusPacingEngine,
            TurnPacingClassifier turnPacingClassifier,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LastPromptSnapshotStore promptSnapshotStore,
            PolicyOverrideService policyOverrideService,
            ChatActivityTracker activityTracker,
            LongPredicate pendingBurstChecker,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                tokenMinter,
                tgCadenceReadOnly,
                defaultDialogMcpBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                directiveOutcomeRecorder,
                inboundMediaPipeline,
                mediaArtifactRepository,
                focusPacingEngine,
                turnPacingClassifier,
                contactSettingsService,
                metrics,
                promptSnapshotStore,
                policyOverrideService,
                activityTracker,
                pendingBurstChecker,
                null,
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            InboundMediaPipeline inboundMediaPipeline,
            MediaArtifactRepository mediaArtifactRepository,
            FocusPacingEngine focusPacingEngine,
            TurnPacingClassifier turnPacingClassifier,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LastPromptSnapshotStore promptSnapshotStore,
            PolicyOverrideService policyOverrideService,
            ChatActivityTracker activityTracker,
            LongPredicate pendingBurstChecker,
            StyleProfileCuratorService styleCuratorService,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jailedDocumentStore,
                webSearchClient,
                tokenMinter,
                tgCadenceReadOnly,
                defaultDialogMcpBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                directiveOutcomeRecorder,
                inboundMediaPipeline,
                mediaArtifactRepository,
                focusPacingEngine,
                turnPacingClassifier,
                contactSettingsService,
                metrics,
                promptSnapshotStore,
                policyOverrideService,
                activityTracker,
                pendingBurstChecker,
                styleCuratorService,
                null,
                jsonMapper,
                clock);
    }

    public DialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            DialogTokenMinter tokenMinter,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            String defaultDialogMcpBaseUrl,
            Duration tokenRefreshMargin,
            int tokenTtlSec,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            InboundMediaPipeline inboundMediaPipeline,
            MediaArtifactRepository mediaArtifactRepository,
            FocusPacingEngine focusPacingEngine,
            TurnPacingClassifier turnPacingClassifier,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LastPromptSnapshotStore promptSnapshotStore,
            PolicyOverrideService policyOverrideService,
            ChatActivityTracker activityTracker,
            LongPredicate pendingBurstChecker,
            StyleProfileCuratorService styleCuratorService,
            StickerEmojiPragmaticsService pragmaticsService,
            JsonMapper jsonMapper,
            Clock clock) {
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        this.toolpackShaper = Objects.requireNonNull(toolpackShaper, "toolpackShaper must not be null");
        this.toolCatalog = Objects.requireNonNull(toolCatalog, "toolCatalog must not be null");
        this.dialogClientOpener = Objects.requireNonNull(dialogClientOpener, "dialogClientOpener must not be null");
        this.llmRouter = Objects.requireNonNull(llmRouter, "llmRouter must not be null");
        this.promptAssembler = Objects.requireNonNull(promptAssembler, "promptAssembler must not be null");
        this.promptResources = Objects.requireNonNull(promptResources, "promptResources must not be null");
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore must not be null");
        this.memoryProvider = Objects.requireNonNull(memoryProvider, "memoryProvider must not be null");
        this.escalationHandler = Objects.requireNonNull(escalationHandler, "escalationHandler must not be null");
        this.shadowDraftNotifier = Objects.requireNonNull(shadowDraftNotifier, "shadowDraftNotifier must not be null");
        this.directiveRepository = Objects.requireNonNull(directiveRepository, "directiveRepository must not be null");
        this.surfacedAbortRepository = Objects.requireNonNull(surfacedAbortRepository, "surfacedAbortRepository must not be null");
        this.shadowDraftRepository = Objects.requireNonNull(shadowDraftRepository, "shadowDraftRepository must not be null");
        this.turnTelemetryRepository = Objects.requireNonNull(turnTelemetryRepository, "turnTelemetryRepository must not be null");
        this.runnerProperties = Objects.requireNonNull(runnerProperties, "runnerProperties must not be null");
        this.jailedDocumentStore = Objects.requireNonNull(jailedDocumentStore, "jailedDocumentStore must not be null");
        this.webSearchClient = Objects.requireNonNull(webSearchClient, "webSearchClient must not be null");
        this.tokenMinter = tokenMinter;
        this.tgCadenceReadOnly = tgCadenceReadOnly;
        this.defaultDialogMcpBaseUrl = (defaultDialogMcpBaseUrl == null || defaultDialogMcpBaseUrl.isBlank())
                ? "http://127.0.0.1:8765"
                : defaultDialogMcpBaseUrl.strip();
        this.tokenRefreshMargin = (tokenRefreshMargin == null || tokenRefreshMargin.isNegative())
                ? Duration.ofSeconds(60)
                : tokenRefreshMargin;
        this.tokenTtlSec = tokenTtlSec > 0 ? tokenTtlSec : 900;
        this.inboundMediaPipeline = Objects.requireNonNull(
                inboundMediaPipeline, "inboundMediaPipeline must not be null");
        this.mediaArtifactRepository = mediaArtifactRepository;
        this.focusPacingEngine = focusPacingEngine != null
                ? focusPacingEngine
                : new FocusPacingEngine(
                        this.policyResolver.catalogProvider(), () -> ThreadLocalRandom.current().nextDouble());
        this.turnPacingClassifier = turnPacingClassifier != null
                ? turnPacingClassifier
                : TurnPacingClassifier.deterministicOnly(this.policyResolver.catalogProvider());
        this.contactSettingsService = contactSettingsService;
        this.metrics = metrics == null ? EnvoyMetrics.noop() : metrics;
        this.promptSnapshotStore = promptSnapshotStore;
        this.policyOverrideService = policyOverrideService;
        this.activityTracker = activityTracker;
        this.pendingBurstChecker = pendingBurstChecker != null ? pendingBurstChecker : ignored -> false;
        this.styleCuratorService = styleCuratorService;
        this.pragmaticsService = pragmaticsService;
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.directiveOutcomeRecorder = directiveOutcomeRecorder != null
                ? directiveOutcomeRecorder
                : defaultDirectiveRecorder(this.directiveRepository, this.clock);
    }

    private static DirectiveOutcomeRecorder defaultDirectiveRecorder(DirectiveRepository repo, Clock clock) {
        return (directiveId, status, summary, evidenceMsgId, evidenceQuote) -> {
            Instant now = clock.instant();
            repo.resolveWithEvidence(directiveId, status, summary, evidenceMsgId, evidenceQuote, now, now);
            String missionId = repo.findById(directiveId).map(Directive::missionId).orElse(null);
            return new DirectiveOutcomeRecorder.Result(directiveId, missionId, status, null, false);
        };
    }

    @Override
    public void handle(DialogTurnContext context) throws InterruptedException {
        Objects.requireNonNull(context, "context must not be null");
        long chatId = context.chatId();
        if (context.isCancelled()) {
            context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
            recordContextCancellation(context, clock.instant(), "Turn cancelled before start");
            return;
        }

        try {
            switch (context.trigger()) {
                case DialogTurnTrigger.IncomingBurstTrigger incoming ->
                        handleIncomingBurst(context, incoming.payload());
                case DialogTurnTrigger.DelayedBurstTrigger delayed ->
                        handleScheduledWake(
                                context,
                                delayed.chatId(),
                                false,
                                delayed.dialogMcpUrl(),
                                delayed.cachedDialogToken(),
                                delayed.tokenExpiresAt(),
                                delayed.burstMessages(),
                                delayed.abortedDraft(),
                                null,
                                delayed.proactivePayloadJson());
                case DialogTurnTrigger.ProactiveWakeTrigger proactive ->
                        handleScheduledWake(
                                context,
                                proactive.chatId(),
                                true,
                                proactive.dialogMcpUrl(),
                                proactive.cachedDialogToken(),
                                proactive.tokenExpiresAt(),
                                List.of(),
                                null,
                                proactive.reason(),
                                proactive.payloadJson());
            }
        } catch (InterruptedException ex) {
            recordContextCancellation(context, clock.instant(), "Turn cancelled (interrupted)");
            throw ex;
        } catch (RuntimeException | Error ex) {
            if (ex instanceof RuntimeException
                    && context.isCancelled()
                    && (Thread.currentThread().isInterrupted() || hasInterruptedCause(ex))) {
                // ADR 0010 §2: Transport/MCP runtime exceptions caused by active cancellation are benign interruptions.
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                recordContextCancellation(context, clock.instant(), "Turn cancelled (interrupted)");
                InterruptedException interrupted = new InterruptedException("Turn cancelled (interrupted)");
                interrupted.initCause(ex);
                throw interrupted;
            }
            String msg = ex.getMessage();
            String errorText = (msg == null || msg.isBlank())
                    ? ex.getClass().getSimpleName()
                    : ex.getClass().getSimpleName() + ": " + msg;
            recordTurnError(chatId, "turn_error", errorText, clock.instant());
            throw ex;
        } finally {
            // ADR 0009 §3: Always clear live active phase when turn exits.
            if (activityTracker != null) {
                activityTracker.clearPhase(chatId);
            }
        }
    }

    private void handleIncomingBurst(DialogTurnContext context, IncomingBurstWebhookPayload latest)
            throws InterruptedException {
        long chatId = context.chatId();
        ContactSettings settings = resolveSettings(chatId);
        if (settings.autonomyPaused()) {
            log.debug("Skipping LLM turn for chat_id={}: autonomy_paused=true", chatId);
            return;
        }
        ResolvedPolicy policy = resolvePolicy(chatId, settings);
        if (policy.mode() == PolicyMode.IGNORE || policy.mode() == PolicyMode.OBSERVE_ONLY) {
            log.debug("Skipping LLM turn for chat_id={} under mode={}", chatId, policy.mode());
            return;
        }

        List<Directive> activeDirectives = directiveRepository.findActiveByChatId(chatId);
        Instant turnStart = clock.instant();
        ZoneId zoneId = runnerProperties.resolvedZoneId();

        // ADR 0006 §1: Mint scoped "rw" only for autonomous turns, "ro" for shadow_draft.
        String requiredMode = requiredTokenMode(policy);
        DialogEndpoint endpoint = resolveOrRefreshDialogEndpoint(
                chatId, requiredMode, null, null, null, turnStart);

        try (DialogClient dialogClient = dialogClientOpener.open(endpoint.url(), endpoint.token())) {
            if (context.isCancelled()) {
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }

            CacheSession.SessionFingerprint fingerprint =
                    CacheSession.SessionFingerprint.of(policy, activeDirectives);

            CacheSession session = sessionStore
                    .getValid(
                            chatId,
                            fingerprint,
                            policy.sessionIdleTtl(),
                            runnerProperties.getMaxSessionTurns(),
                            policy.dynamicContextBudgetTokens(),
                            turnStart)
                    .orElse(null);

            startPhaseReadingChat(chatId);
            ReadChatResponse readResponse;
            if (session == null) {
                readResponse = dialogClient.readChat(runnerProperties.getMaxInitialHistoryMessages(), null, null, null);
            } else {
                // ADR 0003 §1: Warm turns strictly reconcile after_msg_id and append at the tail.
                readResponse = dialogClient.readChat(null, null, null, session.lastReconciledMsgId());
            }

            if (context.isCancelled()) {
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }

            reconcileHumanMessageSafely(chatId, readResponse.lastHumanMessageAt());

            // ADR 0004 §4, ADR 0005 §1: Serialize turns behind any in-flight outbound send_message job before
            // running media gate, early_read_before_llm, or LLM inference.
            OutboundWaitResult outboundWait = awaitActiveOutboundSendAndRefreshRead(
                    context, chatId, dialogClient, readResponse, session);
            if (outboundWait.outcome() == OutboundWaitOutcome.TAKEOVER_ABORT) {
                recordTurnInterruption(
                        chatId,
                        "human_takeover",
                        "Aborted: owner active in chat (human takeover)",
                        clock.instant());
                return;
            }
            if (outboundWait.outcome() == OutboundWaitOutcome.CANCELLED) {
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }
            readResponse = outboundWait.readResponse();

            List<WebhookBurstMessage> allBurstMessages = context.coalescedBursts().stream()
                    .flatMap(b -> b.burstMessages().stream())
                    .toList();
            int effectiveUnreadCount = outboundWait.waited()
                    ? readResponse.unreadCount()
                    : (readResponse.unreadCount() > 0 ? readResponse.unreadCount() : latest.unreadCount());
            boolean daemonInChat = outboundWait.waited()
                    ? readResponse.daemonInChat()
                    : (readResponse.daemonInChat() || latest.daemonInChat());
            Long authoritativeLastInChat = maxNullable(readResponse.lastDaemonInChatAt(), latest.lastDaemonInChatAt());
            focusPacingEngine.reconcileViewport(policy, chatId, daemonInChat, authoritativeLastInChat, turnStart);
            boolean recentlyInChat = computeRecentlyInChat(chatId, latest, readResponse, session, turnStart);
            List<MessageRecord> activePeerMessages = selectActivePeerMessages(
                    readResponse, session, allBurstMessages, false, effectiveUnreadCount);

            startPhaseProcessingMedia(chatId);
            InboundMediaPipeline.TurnMediaPlan mediaPlan = inboundMediaPipeline.processTurnMedia(
                    new InboundMediaPipeline.TurnMediaInput(
                            chatId,
                            policy,
                            endpoint.url(),
                            endpoint.token(),
                            readResponse.messages(),
                            activePeerMessages,
                            supportsVision(policy.model()),
                            recentlyInChat,
                            effectiveUnreadCount));

            if (context.isCancelled()) {
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }

            if (mediaPlan.shouldShortCircuitPreLlm()) {
                handlePreLlmEscalationShortCircuit(
                        context,
                        chatId,
                        latest.displayName(),
                        policy,
                        effectiveUnreadCount,
                        policy.typingPatience(),
                        recentlyInChat,
                        session,
                        mediaPlan.preLlmSilentEscalation(),
                        dialogClient);
                return;
            }

            boolean earlyReadSent = false;
            boolean earlyReadAlreadyReadInChat = false;
            Instant earlyTypingStartedAt = null;
            Double earlyTypingDelaySec = null;
            EarlyReadResult earlyReadResult = tryEarlyReadBeforeLlm(
                    chatId,
                    policy,
                    effectiveUnreadCount,
                    daemonInChat,
                    latest.settleElapsedSec(),
                    readResponse,
                    activePeerMessages,
                    allBurstMessages,
                    dialogClient);
            if (earlyReadResult.outcome() == EarlyReadOutcome.TAKEOVER_ABORT) {
                recordTurnInterruption(
                        chatId,
                        "human_takeover",
                        "Aborted: owner active in chat (human takeover)",
                        clock.instant());
                return;
            }
            if (earlyReadResult.outcome() == EarlyReadOutcome.SENT) {
                earlyReadSent = true;
                earlyReadAlreadyReadInChat = earlyReadResult.alreadyReadInChat();
                if (daemonInChat) {
                    earlyTypingStartedAt = clock.instant();
                    earlyTypingDelaySec = earlyReadResult.typingDelaySec();
                }
                effectiveUnreadCount = 0;
                recentlyInChat = true;
                lastVisibleActionByChat.put(chatId, clock.instant());
            }

            Map<Long, MediaArtifact> mergedArtifacts = loadHistoricalAndTurnArtifacts(
                    chatId, readResponse.messages(), mediaPlan.turnArtifacts());
            Map<String, String> stickerVisualSummaries = loadStickerVisualSummaries(readResponse.messages());
            List<LlmContentPart.ImagePart> activeImages = collectActiveImages(mediaPlan.activeImagePartsByMsgId());

            List<String> shapedToolNames;
            if (session == null) {
                // ADR 0005 §1, §5 / ADR 0012 §3 / ADR 0013 §3: resolve curated style & pragmatics profiles non-blockingly on cold wake.
                WakeStyleResolution effectiveStyle = resolveStyleForColdWake(chatId, policy);
                ResolvedPragmaticsProfile resolvedPragmatics = resolvePragmaticsForColdWake(chatId, policy);
                boolean pragmaticsCurationActive = isPragmaticsCurationActive(policy);
                Set<String> groundedStickerIds = extractGroundedStickerIds(resolvedPragmatics);
                shapedToolNames = shapeTools(policy, activeDirectives, !groundedStickerIds.isEmpty());
                session = wakeNewSession(
                        chatId,
                        latest.displayName(),
                        latest.username(),
                        settings.externalPeerId(),
                        effectiveStyle,
                        resolvedPragmatics,
                        pragmaticsCurationActive,
                        groundedStickerIds,
                        policy,
                        activeDirectives,
                        shapedToolNames,
                        fingerprint,
                        readResponse,
                        activePeerMessages,
                        zoneId,
                        turnStart,
                        mergedArtifacts,
                        mediaPlan.activeVisualMsgIds(),
                        stickerVisualSummaries,
                        activeImages);
                sessionStore.put(session);
                triggerColdWakeBackgroundCuration(chatId, policy, effectiveStyle);
            } else {
                reconcileWarmSession(
                        session,
                        readResponse,
                        zoneId,
                        mergedArtifacts,
                        mediaPlan.activeVisualMsgIds(),
                        stickerVisualSummaries,
                        activeImages);
                shapedToolNames = shapeTools(policy, activeDirectives, !session.groundedStickerIds().isEmpty());
            }
            List<LlmToolDefinition> toolDefs = toolCatalog.resolve(shapedToolNames);

            if (context.isCancelled()) {
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }

            // ADR 0003 §1: Deduplicate aborted_draft surfacing at most once per job_id in data/envoy.db.
            AbortedDraftSummary newlySurfacedAbort = resolveNewlySurfacedAbort(
                    chatId, latest.abortedDraft(), readResponse.lastAbortedDraft(), turnStart);

            Long timeSinceLastMessageSec = resolveBlock4TimeSinceLastMessageSec(
                    session, turnStart, allBurstMessages, activePeerMessages);
            String block4Suffix = promptAssembler.buildBlock4VolatileSuffix(
                    turnStart,
                    zoneId,
                    effectiveUnreadCount,
                    newlySurfacedAbort,
                    allBurstMessages,
                    null,
                    null,
                    mediaPlan.mediaGateNotices(),
                    recentlyInChat,
                    readResponse.activeOutboundJob(),
                    timeSinceLastMessageSec);

            TurnTarget target = new TurnTarget(
                    chatId,
                    latest.displayName(),
                    latest.username(),
                    settings.externalPeerId(),
                    policy.typingPatience(),
                    recentlyInChat,
                    mediaPlan.pendingSoftStallEscalation());

            executeTurnLoop(
                    context,
                    session,
                    policy,
                    target,
                    effectiveUnreadCount,
                    allBurstMessages,
                    toolDefs,
                    block4Suffix,
                    earlyReadSent,
                    earlyReadAlreadyReadInChat,
                    earlyTypingStartedAt,
                    earlyTypingDelaySec,
                    dialogClient);
        }
    }

    private void handleScheduledWake(
            DialogTurnContext context,
            long chatId,
            boolean proactive,
            String dialogMcpUrl,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            List<WebhookBurstMessage> burstMessages,
            AbortedDraftSummary wakeAbortedDraft,
            String wakeReason,
            String proactivePayloadJson)
            throws InterruptedException {
        Instant turnStart = clock.instant();
        ZoneId zoneId = runnerProperties.resolvedZoneId();

        // ADR 0006 §1–§4: Resolve Envoy-owned ContactSettings + 3-tier policy before minting or reading.
        ContactSettings preSettings = resolveSettings(chatId);
        ResolvedPolicy prePolicy = resolvePolicy(chatId, preSettings);
        if (prePolicy.mode() == PolicyMode.IGNORE || prePolicy.mode() == PolicyMode.OBSERVE_ONLY) {
            log.debug("Silently cancelling scheduled wake pre-read for chat_id={} under mode={}", chatId, prePolicy.mode());
            context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
            return;
        }

        // While paused, open read_chat with a read-only token so last_human_message_at reconciliation can run
        // without granting write capability; upgrade to "rw" below if reconciled and policy is AUTONOMOUS.
        String initialMode = preSettings.autonomyPaused() ? "ro" : requiredTokenMode(prePolicy);
        DialogEndpoint endpoint = resolveOrRefreshDialogEndpoint(
                chatId, initialMode, dialogMcpUrl, cachedDialogToken, tokenExpiresAt, turnStart);

        DialogClient upgradedClient = null;
        try (DialogClient preCheckClient = dialogClientOpener.open(endpoint.url(), endpoint.token())) {
            DialogClient activeClient = preCheckClient;
            if (context.isCancelled()) {
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }

            CacheSession peeked = sessionStore.peek(chatId).orElse(null);
            if (peeked != null
                    && sessionStore.getValid(
                            chatId,
                            peeked.fingerprint(),
                            prePolicy.sessionIdleTtl(),
                            runnerProperties.getMaxSessionTurns(),
                            prePolicy.dynamicContextBudgetTokens(),
                            turnStart).isEmpty()) {
                peeked = null;
            }
            startPhaseReadingChat(chatId);
            ReadChatResponse readResponse = peeked == null
                    ? preCheckClient.readChat(runnerProperties.getMaxInitialHistoryMessages(), null, null, null)
                    : preCheckClient.readChat(null, null, null, peeked.lastReconciledMsgId());

            if (context.isCancelled()) {
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }

            // ADR 0006 §4: Reconcile factual last_human_message_at BEFORE checking autonomyPaused.
            reconcileHumanMessageSafely(chatId, readResponse.lastHumanMessageAt());

            // ADR 0004 §3: Silently cancel delayed incoming_burst wakes when owner is active; defer proactive
            // mission/directive wakes while active directives remain so they retry after human activity subsides.
            if (readResponse.humanActiveInChatRecently()) {
                if (proactive && !directiveRepository.findActiveByChatId(chatId).isEmpty()) {
                    log.info(
                            "Deferring proactive wake for chat_id={}: human active in chat recently",
                            chatId);
                    context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.DEFERRED);
                    return;
                }
                log.info("Silently cancelling scheduled wake for chat_id={}: human active in chat recently", chatId);
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                return;
            }

            ContactSettings settings = resolveSettings(chatId);
            if (settings.autonomyPaused()) {
                log.info("Silently cancelling scheduled wake for chat_id={}: autonomy_paused == true", chatId);
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                return;
            }

            ResolvedPolicy policy = resolvePolicy(chatId, settings);
            if (policy.mode() == PolicyMode.IGNORE || policy.mode() == PolicyMode.OBSERVE_ONLY) {
                log.debug("Silently cancelling scheduled wake for chat_id={} under mode={}", chatId, policy.mode());
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                return;
            }

            String requiredMode = requiredTokenMode(policy);
            if (!requiredMode.equalsIgnoreCase(endpoint.mode())) {
                endpoint = resolveOrRefreshDialogEndpoint(
                        chatId, requiredMode, null, null, null, clock.instant());
                upgradedClient = dialogClientOpener.open(endpoint.url(), endpoint.token());
                activeClient = upgradedClient;
                if (context.isCancelled()) {
                    context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                    recordContextCancellation(context, clock.instant(), "Turn cancelled");
                    return;
                }
            }

            List<Directive> activeDirectives = directiveRepository.findActiveByChatId(chatId);

            CacheSession.SessionFingerprint fingerprint =
                    CacheSession.SessionFingerprint.of(policy, activeDirectives);
            CacheSession session = sessionStore
                    .getValid(
                            chatId,
                            fingerprint,
                            policy.sessionIdleTtl(),
                            runnerProperties.getMaxSessionTurns(),
                            policy.dynamicContextBudgetTokens(),
                            turnStart)
                    .orElse(null);

            if (session == null && peeked != null) {
                // Warm candidate expired or fingerprint drifted while sleeping; reload full initial window.
                startPhaseReadingChat(chatId);
                readResponse = activeClient.readChat(runnerProperties.getMaxInitialHistoryMessages(), null, null, null);
                if (context.isCancelled()) {
                    context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                    recordContextCancellation(context, clock.instant(), "Turn cancelled");
                    return;
                }
            }

            // ADR 0004 §4, ADR 0005 §1: Serialize turns behind any in-flight outbound send_message job before
            // running media gate, early_read_before_llm, or LLM inference.
            OutboundWaitResult outboundWait = awaitActiveOutboundSendAndRefreshRead(
                    context, chatId, activeClient, readResponse, session);
            if (outboundWait.outcome() == OutboundWaitOutcome.TAKEOVER_ABORT) {
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                recordTurnInterruption(
                        chatId,
                        "human_takeover",
                        "Aborted: owner active in chat (human takeover)",
                        clock.instant());
                return;
            }
            if (outboundWait.outcome() == OutboundWaitOutcome.CANCELLED) {
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }
            readResponse = outboundWait.readResponse();
            if (outboundWait.waited() && readResponse.humanActiveInChatRecently()) {
                if (proactive && !directiveRepository.findActiveByChatId(chatId).isEmpty()) {
                    log.info(
                            "Deferring proactive wake after outbound wait for chat_id={}: human active in chat recently",
                            chatId);
                    context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.DEFERRED);
                    return;
                }
                log.info(
                        "Silently cancelling scheduled wake after outbound wait for chat_id={}: human active in chat recently",
                        chatId);
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                return;
            }
            // ADR 0010 §1: Check zero-unread delayed burst cancellation only after awaitActiveOutboundSendAndRefreshRead
            // drains any in-flight send_message job and refreshes readResponse, so reactive live-viewport or outbound
            // send read acks are not misclassified as manual phone reads.
            if (!proactive
                    && (proactivePayloadJson == null || proactivePayloadJson.isBlank())
                    && readResponse.unreadCount() == 0
                    && !shouldProceedOnZeroUnreadDelayedBurst(readResponse, burstMessages, outboundWait.waited())) {
                log.info("Silently cancelling delayed burst wake for chat_id={}: unread_count == 0", chatId);
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                return;
            }

            String displayName = (readResponse.displayName() == null || readResponse.displayName().isBlank())
                    ? "Peer " + chatId
                    : readResponse.displayName();
            String username = readResponse.username();
            String externalPeerId = settings.externalPeerId();
            int effectiveUnreadCount = readResponse.unreadCount();
            double patience = policy.typingPatience();

            boolean daemonInChat = readResponse.daemonInChat();
            focusPacingEngine.reconcileViewport(policy, chatId, daemonInChat, readResponse.lastDaemonInChatAt(), turnStart);
            boolean recentlyInChat = computeRecentlyInChat(chatId, null, readResponse, session, turnStart);
            List<MessageRecord> activePeerMessages = selectActivePeerMessages(
                    readResponse, session, burstMessages, proactive, effectiveUnreadCount);

            startPhaseProcessingMedia(chatId);
            InboundMediaPipeline.TurnMediaPlan mediaPlan = inboundMediaPipeline.processTurnMedia(
                    new InboundMediaPipeline.TurnMediaInput(
                            chatId,
                            policy,
                            endpoint.url(),
                            endpoint.token(),
                            readResponse.messages(),
                            activePeerMessages,
                            supportsVision(policy.model()),
                            recentlyInChat,
                            effectiveUnreadCount));

            if (context.isCancelled()) {
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }

            if (mediaPlan.shouldShortCircuitPreLlm()) {
                boolean escalated = handlePreLlmEscalationShortCircuit(
                        context,
                        chatId,
                        displayName,
                        policy,
                        effectiveUnreadCount,
                        patience,
                        recentlyInChat,
                        session,
                        mediaPlan.preLlmSilentEscalation(),
                        activeClient);
                context.markWakeOutcome(
                        escalated
                                ? DialogTurnTrigger.WakeTerminalStatus.COMPLETED
                                : DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                return;
            }

            boolean earlyReadSent = false;
            boolean earlyReadAlreadyReadInChat = false;
            Instant earlyTypingStartedAt = null;
            Double earlyTypingDelaySec = null;
            EarlyReadResult earlyReadResult = tryEarlyReadBeforeLlm(
                    chatId,
                    policy,
                    effectiveUnreadCount,
                    daemonInChat,
                    null,
                    readResponse,
                    activePeerMessages,
                    burstMessages,
                    activeClient);
            if (earlyReadResult.outcome() == EarlyReadOutcome.TAKEOVER_ABORT) {
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                recordTurnInterruption(
                        chatId,
                        "human_takeover",
                        "Aborted: owner active in chat (human takeover)",
                        clock.instant());
                return;
            }
            if (earlyReadResult.outcome() == EarlyReadOutcome.SENT) {
                earlyReadSent = true;
                earlyReadAlreadyReadInChat = earlyReadResult.alreadyReadInChat();
                if (daemonInChat) {
                    earlyTypingStartedAt = clock.instant();
                    earlyTypingDelaySec = earlyReadResult.typingDelaySec();
                }
                effectiveUnreadCount = 0;
                recentlyInChat = true;
                lastVisibleActionByChat.put(chatId, clock.instant());
            }

            Map<Long, MediaArtifact> mergedArtifacts = loadHistoricalAndTurnArtifacts(
                    chatId, readResponse.messages(), mediaPlan.turnArtifacts());
            Map<String, String> stickerVisualSummaries = loadStickerVisualSummaries(readResponse.messages());
            List<LlmContentPart.ImagePart> activeImages = collectActiveImages(mediaPlan.activeImagePartsByMsgId());

            List<String> shapedToolNames;
            if (session == null) {
                // ADR 0005 §1, §5 / ADR 0012 §3 / ADR 0013 §3: resolve curated style & pragmatics profiles non-blockingly on cold wake.
                WakeStyleResolution effectiveStyle = resolveStyleForColdWake(chatId, policy);
                ResolvedPragmaticsProfile resolvedPragmatics = resolvePragmaticsForColdWake(chatId, policy);
                boolean pragmaticsCurationActive = isPragmaticsCurationActive(policy);
                Set<String> groundedStickerIds = extractGroundedStickerIds(resolvedPragmatics);
                shapedToolNames = shapeTools(policy, activeDirectives, !groundedStickerIds.isEmpty());
                session = wakeNewSession(
                        chatId,
                        displayName,
                        username,
                        externalPeerId,
                        effectiveStyle,
                        resolvedPragmatics,
                        pragmaticsCurationActive,
                        groundedStickerIds,
                        policy,
                        activeDirectives,
                        shapedToolNames,
                        fingerprint,
                        readResponse,
                        activePeerMessages,
                        zoneId,
                        turnStart,
                        mergedArtifacts,
                        mediaPlan.activeVisualMsgIds(),
                        stickerVisualSummaries,
                        activeImages);
                sessionStore.put(session);
                triggerColdWakeBackgroundCuration(chatId, policy, effectiveStyle);
            } else {
                reconcileWarmSession(
                        session,
                        readResponse,
                        zoneId,
                        mergedArtifacts,
                        mediaPlan.activeVisualMsgIds(),
                        stickerVisualSummaries,
                        activeImages);
                shapedToolNames = shapeTools(policy, activeDirectives, !session.groundedStickerIds().isEmpty());
            }
            List<LlmToolDefinition> toolDefs = toolCatalog.resolve(shapedToolNames);

            if (context.isCancelled()) {
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }

            AbortedDraftSummary newlySurfacedAbort = resolveNewlySurfacedAbort(
                    chatId, wakeAbortedDraft, readResponse.lastAbortedDraft(), turnStart);
            Long timeSinceLastMessageSec = resolveBlock4TimeSinceLastMessageSec(
                    session, turnStart, burstMessages, activePeerMessages);
            String block4Suffix = promptAssembler.buildBlock4VolatileSuffix(
                    turnStart,
                    zoneId,
                    effectiveUnreadCount,
                    newlySurfacedAbort,
                    burstMessages,
                    wakeReason,
                    proactivePayloadJson,
                    mediaPlan.mediaGateNotices(),
                    recentlyInChat,
                    readResponse.activeOutboundJob(),
                    timeSinceLastMessageSec);

            TurnTarget target = new TurnTarget(
                    chatId,
                    displayName,
                    username,
                    externalPeerId,
                    patience,
                    recentlyInChat,
                    mediaPlan.pendingSoftStallEscalation());

            executeTurnLoop(
                    context,
                    session,
                    policy,
                    target,
                    effectiveUnreadCount,
                    burstMessages,
                    toolDefs,
                    block4Suffix,
                    earlyReadSent,
                    earlyReadAlreadyReadInChat,
                    earlyTypingStartedAt,
                    earlyTypingDelaySec,
                    activeClient);
            context.markWakeOutcome(
                    context.isCancelled()
                            ? DialogTurnTrigger.WakeTerminalStatus.CANCELLED
                            : DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        } finally {
            if (upgradedClient != null) {
                // Close any upgraded client opened separately from preCheckClient.
                try {
                    upgradedClient.close();
                } catch (RuntimeException ex) {
                    log.debug("Failed to close upgraded dialog client for chat_id={}: {}", chatId, ex.getMessage());
                }
            }
        }
    }

    private ContactSettings resolveSettings(long chatId) {
        return contactSettingsService != null
                ? contactSettingsService.getOrDefault(chatId)
                : ContactSettings.defaultFor(chatId);
    }

    private ResolvedPolicy resolvePolicy(long chatId, ContactSettings settings) {
        return policyResolver.resolve(chatId, settings.tags());
    }

    private static String requiredTokenMode(ResolvedPolicy policy) {
        return policy.mode() == PolicyMode.AUTONOMOUS ? "rw" : "ro";
    }

    private void reconcileHumanMessageSafely(long chatId, Long lastHumanMessageAt) {
        if (contactSettingsService == null || lastHumanMessageAt == null) {
            return;
        }
        contactSettingsService.reconcileHumanMessage(chatId, Instant.ofEpochSecond(lastHumanMessageAt));
    }

    private DialogEndpoint resolveOrRefreshDialogEndpoint(
            long chatId,
            String requiredMode,
            String dialogMcpUrl,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            Instant now) {
        CachedDialogEndpoint cached = cachedEndpointsByChat.get(chatId);
        if (cached != null
                && cached.token() != null
                && !cached.token().isBlank()
                && cached.expiresAt() != null
                && cached.expiresAt().isAfter(now.plus(tokenRefreshMargin))
                && requiredMode.equalsIgnoreCase(cached.mode())) {
            return new DialogEndpoint(cached.url(), cached.token(), cached.mode());
        }
        boolean triggerTokenValid = cachedDialogToken != null
                && !cachedDialogToken.isBlank()
                && tokenExpiresAt != null
                && tokenExpiresAt.isAfter(now.plus(tokenRefreshMargin));
        if (triggerTokenValid) {
            String url = (dialogMcpUrl != null && !dialogMcpUrl.isBlank())
                    ? dialogMcpUrl
                    : joinDialogEndpoint(defaultDialogMcpBaseUrl);
            return new DialogEndpoint(url, cachedDialogToken, requiredMode);
        }
        if (tokenMinter == null) {
            throw new IllegalStateException(
                    "DialogTokenMinter is required to mint or refresh " + requiredMode + " dialog token for chat_id=" + chatId);
        }
        MintedDialogTokenResponse minted = tokenMinter.mintDialogToken(chatId, requiredMode, tokenTtlSec);
        String url = (minted.dialogMcpUrl() != null && !minted.dialogMcpUrl().isBlank())
                ? minted.dialogMcpUrl()
                : joinDialogEndpoint(defaultDialogMcpBaseUrl);
        String mintedMode = (minted.mode() != null && !minted.mode().isBlank())
                ? minted.mode().strip().toLowerCase(Locale.ROOT)
                : requiredMode;
        Instant exp = minted.exp() > 0 ? Instant.ofEpochSecond(minted.exp()) : now.plusSeconds(tokenTtlSec);
        cachedEndpointsByChat.put(chatId, new CachedDialogEndpoint(url, minted.dialogMcpToken(), mintedMode, exp));
        return new DialogEndpoint(url, minted.dialogMcpToken(), mintedMode);
    }

    private static String joinDialogEndpoint(String baseUrl) {
        String trimmed = baseUrl.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed + "/mcp/dialog";
    }

    private List<String> shapeTools(
            ResolvedPolicy policy, List<Directive> activeDirectives, boolean hasGroundedStickerCatalog) {
        return toolpackShaper.shapeTools(
                policy,
                jailedDocumentStore.isAvailable(),
                webSearchClient.isAvailable(),
                !activeDirectives.isEmpty(),
                memoryProvider.isAvailable(),
                hasGroundedStickerCatalog);
    }

    private ResolvedPragmaticsProfile resolvePragmaticsForColdWake(long chatId, ResolvedPolicy policy) {
        if (pragmaticsService == null) {
            return null;
        }
        try {
            return pragmaticsService.resolvePragmaticsForBlock2(chatId).orElse(null);
        } catch (RuntimeException ex) {
            log.warn("Failed to resolve pragmatics profile for chat_id={}: {}", chatId, ex.getMessage());
            return null;
        }
    }

    private void triggerColdWakeBackgroundCuration(
            long chatId, ResolvedPolicy policy, WakeStyleResolution effectiveStyle) {
        // ADR 0012 §3.5 / ADR 0013 §3: trigger async style & pragmatics curation strictly after
        // sessionStore.put(session) so fast completions cannot evict before the cold-wake session is stored.
        if (effectiveStyle != null
                && effectiveStyle.triggerBackgroundCuration()
                && styleCuratorService != null) {
            try {
                styleCuratorService.maybeTriggerBackgroundCurationOnColdWake(
                        chatId, policy, effectiveStyle.rawStyleProfile());
            } catch (RuntimeException ex) {
                log.debug("Failed to trigger background style curation for chat_id={}: {}", chatId, ex.getMessage());
            }
        }
        if (pragmaticsService != null) {
            try {
                pragmaticsService.maybeTriggerBackgroundCurationOnColdWake(chatId, policy);
            } catch (RuntimeException ex) {
                log.debug("Failed to trigger background pragmatics curation for chat_id={}: {}", chatId, ex.getMessage());
            }
        }
    }

    private boolean isPragmaticsCurationActive(ResolvedPolicy policy) {
        return pragmaticsService != null && pragmaticsService.isEnabledFor(policy);
    }

    private static Set<String> extractGroundedStickerIds(ResolvedPragmaticsProfile pragmatics) {
        if (pragmatics == null || pragmatics.stickers().isEmpty()) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (ResolvedPragmaticsProfile.ResolvedSticker sticker : pragmatics.stickers()) {
            if (sticker != null && sticker.stickerId() != null && !sticker.stickerId().isBlank()) {
                ids.add(sticker.stickerId().strip());
            }
        }
        return Set.copyOf(ids);
    }

    private Map<String, String> loadStickerVisualSummaries(List<MessageRecord> messages) {
        if (pragmaticsService == null || messages == null || messages.isEmpty()) {
            return Map.of();
        }
        Set<String> stickerIds = new LinkedHashSet<>();
        for (MessageRecord m : messages) {
            if (m != null
                    && m.deletedAt() == null
                    && m.mediaMeta() != null
                    && m.mediaMeta().stickerId() != null
                    && !m.mediaMeta().stickerId().isBlank()) {
                stickerIds.add(m.mediaMeta().stickerId().strip());
            }
        }
        if (stickerIds.isEmpty()) {
            return Map.of();
        }
        return pragmaticsService.findVisualSummaries(stickerIds);
    }

    private WakeStyleResolution resolveStyleForColdWake(long chatId, ResolvedPolicy policy) {
        PolicyCatalog.Defaults.StyleCurator curatorConfig =
                policyResolver.catalogProvider().current().defaults().styleCurator();
        if (styleCuratorService != null && styleCuratorService.isEnabledFor(policy)) {
            Optional<ResolvedStyleProfile> curated = styleCuratorService.resolveCuratedForBlock2(chatId);
            if (curated.isPresent()) {
                return new WakeStyleResolution(null, curated.get(), true);
            }
            int fallbackCap = policy.styleSampleTurns() != null
                    ? policy.styleSampleTurns()
                    : PolicyCatalog.Defaults.DEFAULT_STYLE_SAMPLE_TURNS;
            int fetchCandidates = Math.max(fallbackCap, curatorConfig.maxCandidateSnippets());
            StyleProfile raw = fetchStyleProfileSafely(
                    chatId, fetchCandidates, curatorConfig.maxPromptGapSec());
            return new WakeStyleResolution(
                    raw, ResolvedStyleProfile.fromMechanical(raw, policy.styleSampleTurns()), raw != null);
        }

        StyleProfile raw = fetchStyleProfileSafely(
                chatId, policy.styleSampleTurns(), curatorConfig.maxPromptGapSec());
        return new WakeStyleResolution(
                raw, ResolvedStyleProfile.fromMechanical(raw, policy.styleSampleTurns()), false);
    }

    private StyleProfile fetchStyleProfileSafely(long chatId, Integer maxCandidates, Integer maxPromptGapSec) {
        if (tgCadenceReadOnly == null) {
            return null;
        }
        try {
            return tgCadenceReadOnly
                    .getStyleProfile(chatId, null, maxCandidates, maxPromptGapSec)
                    .orElse(null);
        } catch (RuntimeException ex) {
            log.warn("Failed to fetch StyleProfile via /mcp/ro for chat_id={}, falling back to cold-start notes", chatId, ex);
            return null;
        }
    }

    private record WakeStyleResolution(
            StyleProfile rawStyleProfile,
            ResolvedStyleProfile resolvedStyleProfile,
            boolean triggerBackgroundCuration) {}

    private OutboundWaitResult awaitActiveOutboundSendAndRefreshRead(
            DialogTurnContext context,
            long chatId,
            DialogClient dialogClient,
            ReadChatResponse initialRead,
            CacheSession session)
            throws InterruptedException {
        ReadChatResponse currentRead = initialRead;
        OutboundJobRecord activeJob = currentRead == null ? null : currentRead.activeOutboundJob();
        if (!isActiveOutboundSendJob(activeJob)) {
            return OutboundWaitResult.noWait(currentRead);
        }

        Duration pollInterval = runnerProperties.getOutboundSendWaitPollInterval();
        Duration timeout = runnerProperties.getOutboundSendWaitTimeout();
        Instant startClock = clock.instant();
        long startNanos = System.nanoTime();
        boolean waited = false;

        // ADR 0016 §3: Drain every queued/in-progress outbound write job in the batch under one shared timeout budget.
        while (isActiveOutboundSendJob(activeJob)) {
            waited = true;
            String jobId = activeJob.jobId();
            log.debug(
                    "Waiting for active outbound {} job_id={} status={} for chat_id={}",
                    activeJob.jobType(),
                    jobId,
                    activeJob.status(),
                    chatId);

            boolean deadlineReached = false;
            while (true) {
                if (context.isCancelled() || hasPendingBurst(chatId)) {
                    return OutboundWaitResult.cancelled();
                }
                if (Thread.interrupted()) {
                    context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                    throw new InterruptedException(
                            "Interrupted while waiting for outbound " + activeJob.jobType() + " job " + jobId);
                }

                String status;
                try {
                    OutboundJobRecord record = dialogClient.getJobStatus(jobId);
                    status = record == null ? null : normalizeJobStatus(record.status());
                } catch (TgCadenceToolException ex) {
                    if (ex.isSilentAbort()) {
                        focusPacingEngine.resetOnTakeover(chatId);
                        log.info(
                                "Outbound wait aborted silently on [{}] while polling job_id={} chat_id={}",
                                ex.reason().code(),
                                jobId,
                                chatId);
                        return OutboundWaitResult.takeoverAbort();
                    }
                    log.warn(
                            "get_job_status failed while waiting for job_id={} chat_id={}: {}",
                            jobId,
                            chatId,
                            ex.getMessage());
                    status = "failed";
                } catch (RuntimeException ex) {
                    log.warn("Unexpected error polling get_job_status for job_id={} chat_id={}", jobId, chatId, ex);
                    status = "failed";
                }

                if (HUMAN_TAKEOVER_JOB_STATUS.equals(status)) {
                    focusPacingEngine.resetOnTakeover(chatId);
                    log.info(
                            "Outbound {} job_id={} ended in aborted_human_takeover for chat_id={}",
                            activeJob.jobType(),
                            jobId,
                            chatId);
                    return OutboundWaitResult.takeoverAbort();
                }
                if (isTerminalOutboundJobStatus(status)) {
                    break;
                }
                if (isOutboundWaitDeadlineReached(startClock, startNanos, timeout)) {
                    log.warn(
                            "Timed out after {}ms waiting for outbound {} job_id={} chat_id={}",
                            timeout.toMillis(),
                            activeJob.jobType(),
                            jobId,
                            chatId);
                    deadlineReached = true;
                    break;
                }
                long sleepMs = pollInterval.toMillis();
                if (sleepMs > 0L) {
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException ex) {
                        context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                        throw ex;
                    }
                }
            }

            if (context.isCancelled() || hasPendingBurst(chatId)) {
                return OutboundWaitResult.cancelled();
            }
            startPhaseReadingChat(chatId);
            ReadChatResponse refreshed = session == null
                    ? dialogClient.readChat(runnerProperties.getMaxInitialHistoryMessages(), null, null, null)
                    : dialogClient.readChat(null, null, null, session.lastReconciledMsgId());
            if (context.isCancelled() || hasPendingBurst(chatId)) {
                return OutboundWaitResult.cancelled();
            }
            reconcileHumanMessageSafely(chatId, refreshed.lastHumanMessageAt());
            currentRead = refreshed;
            activeJob = currentRead.activeOutboundJob();
            if (deadlineReached || isOutboundWaitDeadlineReached(startClock, startNanos, timeout)) {
                if (isActiveOutboundSendJob(activeJob)) {
                    log.warn(
                            "Outbound batch wait budget {}ms exhausted with active {} job_id={} remaining for chat_id={}",
                            timeout.toMillis(),
                            activeJob.jobType(),
                            activeJob.jobId(),
                            chatId);
                }
                break;
            }
        }
        return waited ? OutboundWaitResult.waited(currentRead) : OutboundWaitResult.noWait(currentRead);
    }

    private static boolean isActiveOutboundSendJob(OutboundJobRecord job) {
        if (job == null || job.jobId() == null || job.jobId().isBlank()) {
            return false;
        }
        String jobType = job.jobType() == null ? "" : job.jobType().strip().toLowerCase(Locale.ROOT);
        if (!ACTIVE_OUTBOUND_WRITE_JOB_TYPES.contains(jobType)) {
            return false;
        }
        String status = normalizeJobStatus(job.status());
        return "queued".equals(status) || "in_progress".equals(status);
    }

    private static String normalizeJobStatus(String status) {
        return (status == null || status.isBlank()) ? null : status.strip().toLowerCase(Locale.ROOT);
    }

    private static boolean isTerminalOutboundJobStatus(String status) {
        return status != null && TERMINAL_OUTBOUND_JOB_STATUSES.contains(status);
    }

    private boolean isOutboundWaitDeadlineReached(Instant startClock, long startNanos, Duration timeout) {
        Duration clockElapsed = Duration.between(startClock, clock.instant());
        Duration wallElapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
        Duration elapsed = clockElapsed.compareTo(wallElapsed) >= 0 ? clockElapsed : wallElapsed;
        return elapsed.compareTo(timeout) >= 0;
    }

    /**
     * Policy-gated pre-LLM {@code mark_as_read} with viewport headroom hold (ADR 0005 §3).
     * Strictly invoked only after pre-LLM media checks pass and never while an outbound job is active.
     */
    private EarlyReadResult tryEarlyReadBeforeLlm(
            long chatId,
            ResolvedPolicy policy,
            int effectiveUnreadCount,
            boolean daemonInChat,
            Double settleElapsedSec,
            ReadChatResponse readResponse,
            List<MessageRecord> activePeerMessages,
            List<WebhookBurstMessage> burstMessages,
            DialogClient dialogClient) {
        if (policy.mode() != PolicyMode.AUTONOMOUS
                || (readResponse != null && readResponse.activeOutboundJob() != null)) {
            return EarlyReadResult.skipped();
        }
        EarlyReadMode mode = policy.earlyReadBeforeLlm();
        boolean hasPeerMessagesToAnswer = (activePeerMessages != null && !activePeerMessages.isEmpty())
                || (burstMessages != null && !burstMessages.isEmpty());
        boolean alreadyReadInChat = effectiveUnreadCount <= 0 && daemonInChat && hasPeerMessagesToAnswer;
        boolean eligible;
        if (effectiveUnreadCount > 0) {
            eligible = switch (mode) {
                case NEVER -> false;
                case IN_CHAT_ONLY -> daemonInChat;
                case ALWAYS_AFTER_MEDIA_GATE -> true;
            };
        } else {
            eligible = mode != EarlyReadMode.NEVER && alreadyReadInChat;
        }
        if (!eligible) {
            return EarlyReadResult.skipped();
        }
        long upToMsgId = findHighestPeerMsgId(readResponse, burstMessages);
        if (upToMsgId <= 0L) {
            return EarlyReadResult.skipped();
        }
        double headroomSec = focusPacingEngine.earlyReadHeadroomSec();
        double offlineSec = focusPacingEngine.sampleOfflineDelaySec(policy, chatId, clock.instant());
        // Cadence Protocol v1.3 / ADR 0005 §3: Overlap in-chat LLM latency with char-scaled read beat + pre-send typing.
        Boolean startTyping = daemonInChat ? Boolean.TRUE : null;
        Double typingDelaySec = null;
        if (daemonInChat) {
            double computedReadBeat = focusPacingEngine.computeInChatReadBeatSec(
                    countUnreadPeerChars(activePeerMessages, burstMessages));
            if (alreadyReadInChat) {
                computedReadBeat = Math.max(0.5, Math.min(computedReadBeat, 1.0));
            }
            if (settleElapsedSec != null && Double.isFinite(settleElapsedSec) && settleElapsedSec > 0.0) {
                // ADR 0005 §1, §3: Credit in-chat burst_settle elapsed wait against read_beat down to a 0.5s floor.
                computedReadBeat = Math.max(0.5, computedReadBeat - settleElapsedSec);
            }
            typingDelaySec = computedReadBeat;
        }
        try {
            dialogClient.markAsRead(upToMsgId, headroomSec, offlineSec, startTyping, typingDelaySec);
            return new EarlyReadResult(EarlyReadOutcome.SENT, typingDelaySec, alreadyReadInChat);
        } catch (TgCadenceToolException ex) {
            if (ex.isSilentAbort()) {
                // ADR 0004 §4, ADR 0005 §3: clean silent abort before LLM inference on [human_takeover_active].
                focusPacingEngine.resetOnTakeover(chatId);
                log.info("Early mark_as_read silently aborted due to [{}] for chat_id={}", ex.reason().code(), chatId);
                return new EarlyReadResult(EarlyReadOutcome.TAKEOVER_ABORT, null, false);
            }
            log.warn("Early mark_as_read failed for chat_id={} up_to_msg_id={}: {}", chatId, upToMsgId, ex.getMessage());
            return EarlyReadResult.skipped();
        } catch (RuntimeException ex) {
            log.warn("Unexpected error during early mark_as_read for chat_id={}: {}", chatId, ex.getMessage());
            return EarlyReadResult.skipped();
        }
    }

    private void trimEarlyReadHoldSafely(
            ResolvedPolicy policy, long chatId, boolean alreadyReadInChat, DialogClient dialogClient) {
        Instant now = clock.instant();
        // ADR 0005 §2–§3: Preserve active in-chat hold when cancelling pre-send typing after an already-read noop.
        double holdSec = alreadyReadInChat
                ? focusPacingEngine.sampleHoldInChatSec(policy, focusPacingEngine.currentFocus(policy, chatId, now))
                : 0.0;
        double offlineSec = focusPacingEngine.sampleOfflineDelaySec(policy, chatId, now);
        try {
            dialogClient.leaveChat(holdSec, offlineSec);
        } catch (RuntimeException ex) {
            log.debug("Runner-internal leave_chat failed after noop for chat_id={}: {}", chatId, ex.getMessage());
        }
    }

    private static int countUnreadPeerChars(
            List<MessageRecord> activePeerMessages, List<WebhookBurstMessage> burstMessages) {
        Map<Long, Integer> charsByMsgId = new LinkedHashMap<>();
        if (activePeerMessages != null) {
            for (MessageRecord msg : activePeerMessages) {
                if (msg != null && msg.deletedAt() == null) {
                    charsByMsgId.put(msg.msgId(), msg.text() == null ? 0 : msg.text().length());
                }
            }
        }
        if (burstMessages != null) {
            for (WebhookBurstMessage bm : burstMessages) {
                if (bm != null) {
                    charsByMsgId.putIfAbsent(bm.msgId(), bm.text() == null ? 0 : bm.text().length());
                }
            }
        }
        int total = 0;
        for (int len : charsByMsgId.values()) {
            total += len;
        }
        return total;
    }

    private static Double computeInChatTypingCreditSec(
            Instant earlyTypingStartedAt, Double earlyTypingDelaySec, Instant now) {
        if (earlyTypingStartedAt == null || now == null) {
            return null;
        }
        double elapsedSec = Duration.between(earlyTypingStartedAt, now).toMillis() / 1000.0;
        // ADR 0005 §3: Deduct the char-scaled pre-send read/think beat before crediting elapsed LLM time.
        double readBeatSec = (earlyTypingDelaySec != null
                        && Double.isFinite(earlyTypingDelaySec)
                        && earlyTypingDelaySec >= 0.0)
                ? earlyTypingDelaySec
                : 0.5;
        double creditSec = elapsedSec - readBeatSec;
        return creditSec > 0.0 ? Math.min(30.0, creditSec) : null;
    }

    private static long findHighestPeerMsgId(
            ReadChatResponse readResponse, List<WebhookBurstMessage> burstMessages) {
        long maxId = 0L;
        if (readResponse != null && readResponse.messages() != null) {
            for (MessageRecord m : readResponse.messages()) {
                if (m != null && m.deletedAt() == null && "peer".equals(resolveOrigin(m)) && m.msgId() > maxId) {
                    maxId = m.msgId();
                }
            }
        }
        if (burstMessages != null) {
            for (WebhookBurstMessage bm : burstMessages) {
                if (bm != null && bm.msgId() > maxId) {
                    maxId = bm.msgId();
                }
            }
        }
        return maxId;
    }

    private static List<TurnPacingClassifier.TurnContextLine> recentContextLines(CacheSession session) {
        if (session == null || session.seenSnapshots().isEmpty()) {
            return List.of();
        }
        List<CacheSession.MessageSnapshot> ordered = session.seenSnapshots().entrySet().stream()
                .filter(e -> e.getKey() != null && e.getValue() != null)
                .filter(e -> e.getValue().text() != null && !e.getValue().text().isBlank())
                .sorted(Map.Entry.comparingByKey())
                .map(Map.Entry::getValue)
                .toList();
        int start = Math.max(0, ordered.size() - 6);
        List<TurnPacingClassifier.TurnContextLine> lines = new ArrayList<>(ordered.size() - start);
        for (int i = start; i < ordered.size(); i++) {
            CacheSession.MessageSnapshot snap = ordered.get(i);
            String role = "peer".equals(snap.origin()) ? "peer" : "owner";
            lines.add(new TurnPacingClassifier.TurnContextLine(role, snap.text()));
        }
        return lines;
    }

    private enum OutboundWaitOutcome {
        PROCEED,
        TAKEOVER_ABORT,
        CANCELLED
    }

    private record OutboundWaitResult(
            OutboundWaitOutcome outcome, boolean waited, ReadChatResponse readResponse) {
        static OutboundWaitResult noWait(ReadChatResponse readResponse) {
            return new OutboundWaitResult(OutboundWaitOutcome.PROCEED, false, readResponse);
        }

        static OutboundWaitResult waited(ReadChatResponse readResponse) {
            return new OutboundWaitResult(OutboundWaitOutcome.PROCEED, true, readResponse);
        }

        static OutboundWaitResult takeoverAbort() {
            return new OutboundWaitResult(OutboundWaitOutcome.TAKEOVER_ABORT, true, null);
        }

        static OutboundWaitResult cancelled() {
            return new OutboundWaitResult(OutboundWaitOutcome.CANCELLED, true, null);
        }
    }

    private enum EarlyReadOutcome {
        SKIPPED,
        SENT,
        TAKEOVER_ABORT
    }

    private record EarlyReadResult(
            EarlyReadOutcome outcome, Double typingDelaySec, boolean alreadyReadInChat) {
        static EarlyReadResult skipped() {
            return new EarlyReadResult(EarlyReadOutcome.SKIPPED, null, false);
        }
    }

    private boolean supportsVision(String model) {
        ResolvedLlmRoute route = llmRouter.resolveRoute(model);
        return route == null || route.supportsVision();
    }

    private boolean computeRecentlyInChat(
            long chatId,
            IncomingBurstWebhookPayload webhook,
            ReadChatResponse readResponse,
            CacheSession existingSession,
            Instant now) {
        Duration window = policyResolver.catalogProvider().current().defaults().recentInChatWindow();
        boolean webhookDaemonInChat = webhook != null && webhook.daemonInChat();
        boolean readDaemonInChat = readResponse.daemonInChat();
        if (readDaemonInChat || webhookDaemonInChat) {
            return true;
        }
        Long webhookLastAt = webhook != null ? webhook.lastDaemonInChatAt() : null;
        Long readLastAt = readResponse.lastDaemonInChatAt();
        Long authoritativeLastAt = maxNullable(readLastAt, webhookLastAt);
        if (authoritativeLastAt != null) {
            return isWithinWindow(Instant.ofEpochSecond(authoritativeLastAt), now, window);
        }

        // Fall back only when tg-cadence viewport fields are absent (lastDaemonInChatAt == null && !daemonInChat).
        if (readResponse.activeOutboundJob() != null) {
            return true;
        }
        Instant localVisible = lastVisibleActionByChat.get(chatId);
        Instant latestDaemonMsg = findLatestDaemonMessageInstant(readResponse, existingSession);
        Instant latestFallback = maxNullable(localVisible, latestDaemonMsg);
        return latestFallback != null && isWithinWindow(latestFallback, now, window);
    }

    private static boolean isWithinWindow(Instant then, Instant now, Duration window) {
        Duration elapsed = Duration.between(then, now);
        return elapsed.compareTo(Duration.ofSeconds(-2)) >= 0 && elapsed.compareTo(window) <= 0;
    }

    private static Instant findLatestDaemonMessageInstant(
            ReadChatResponse readResponse, CacheSession existingSession) {
        long maxTs = 0L;
        if (readResponse != null && readResponse.messages() != null) {
            for (MessageRecord m : readResponse.messages()) {
                if (m != null && m.deletedAt() == null && "daemon".equals(resolveOrigin(m)) && m.timestamp() > maxTs) {
                    maxTs = m.timestamp();
                }
            }
        }
        if (existingSession != null) {
            for (CacheSession.MessageSnapshot snap : existingSession.seenSnapshots().values()) {
                if ("daemon".equals(snap.origin()) && snap.timestampSec() > maxTs) {
                    maxTs = snap.timestampSec();
                }
            }
        }
        return maxTs > 0L ? Instant.ofEpochSecond(maxTs) : null;
    }

    private static <T extends Comparable<T>> T maxNullable(T a, T b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static boolean shouldProceedOnZeroUnreadDelayedBurst(
            ReadChatResponse readResponse,
            List<WebhookBurstMessage> burstMessages,
            boolean waitedForOutbound) {
        if (readResponse == null) {
            return false;
        }
        Map<Long, MessageRecord> readMessagesById = new LinkedHashMap<>();
        Long maxReadPeerMsgId = null;
        Long maxReadPeerTimestampSec = null;
        Long maxHumanMsgId = null;
        Long maxHumanTimestampSec = null;
        if (readResponse.messages() != null) {
            for (MessageRecord m : readResponse.messages()) {
                if (m == null || m.deletedAt() != null) {
                    continue;
                }
                readMessagesById.put(m.msgId(), m);
                String origin = resolveOrigin(m);
                if ("peer".equals(origin)) {
                    if (maxReadPeerMsgId == null || m.msgId() > maxReadPeerMsgId) {
                        maxReadPeerMsgId = m.msgId();
                        maxReadPeerTimestampSec = m.timestamp();
                    }
                } else if ("human".equals(origin)) {
                    maxHumanMsgId = maxNullable(maxHumanMsgId, m.msgId());
                    maxHumanTimestampSec = maxNullable(maxHumanTimestampSec, m.timestamp());
                }
            }
        }

        Long maxBurstMsgId = null;
        Long maxBurstTimestampSec = null;
        if (burstMessages != null) {
            for (WebhookBurstMessage bm : burstMessages) {
                if (bm == null) {
                    continue;
                }
                maxBurstMsgId = maxNullable(maxBurstMsgId, bm.msgId());
                Long tsSec = parseBurstTimestampSec(bm.timestamp());
                if (tsSec == null) {
                    MessageRecord matched = readMessagesById.get(bm.msgId());
                    if (matched != null) {
                        tsSec = matched.timestamp();
                    }
                }
                maxBurstTimestampSec = maxNullable(maxBurstTimestampSec, tsSec);
            }
        }

        boolean hasPeerMessage = maxBurstMsgId != null || maxReadPeerMsgId != null;
        Long newestPeerMsgId;
        Long newestPeerTimestampSec;
        if (maxBurstMsgId != null && (maxReadPeerMsgId == null || maxBurstMsgId >= maxReadPeerMsgId)) {
            newestPeerMsgId = maxBurstMsgId;
            newestPeerTimestampSec = maxBurstTimestampSec;
        } else {
            newestPeerMsgId = maxReadPeerMsgId;
            newestPeerTimestampSec = maxReadPeerTimestampSec;
        }

        boolean humanSuperseded = isHumanNewerThan(
                maxHumanMsgId,
                maxHumanTimestampSec,
                readResponse.lastHumanMessageAt(),
                newestPeerMsgId,
                newestPeerTimestampSec);

        // ADR 0010 §1: (1) An active daemon send_message job just completed (which marks the chat read),
        // and a peer message in readResponse or burstMessages remains unanswered by any newer human message.
        if (waitedForOutbound && hasPeerMessage && !humanSuperseded) {
            return true;
        }

        // ADR 0010 §1: (2) Envoy's own live viewport emitted the reactive read ack (daemon_in_chat == true or
        // last_daemon_in_chat_at >= newest burst timestamp) and no outgoing origin=="human" message postdates it.
        boolean viewportAcked = readResponse.daemonInChat()
                || (readResponse.lastDaemonInChatAt() != null
                        && maxBurstTimestampSec != null
                        && readResponse.lastDaemonInChatAt() >= maxBurstTimestampSec);
        return viewportAcked && !humanSuperseded;
    }

    private static boolean isHumanNewerThan(
            Long maxHumanMsgId,
            Long maxHumanTimestampSec,
            Long lastHumanMessageAt,
            Long referenceMsgId,
            Long referenceTimestampSec) {
        if (maxHumanMsgId != null && referenceMsgId != null && maxHumanMsgId > referenceMsgId) {
            return true;
        }
        if (maxHumanTimestampSec != null && referenceTimestampSec != null && maxHumanTimestampSec > referenceTimestampSec) {
            return true;
        }
        if (lastHumanMessageAt != null && referenceTimestampSec != null && lastHumanMessageAt > referenceTimestampSec) {
            return true;
        }
        return referenceMsgId == null
                && referenceTimestampSec == null
                && (maxHumanMsgId != null || lastHumanMessageAt != null);
    }

    private static Long parseBurstTimestampSec(String rawTimestamp) {
        if (rawTimestamp == null || rawTimestamp.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(rawTimestamp.strip()).toInstant().getEpochSecond();
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static String resolveOrigin(MessageRecord m) {
        if (m.origin() != null && !m.origin().isBlank()) {
            return m.origin().strip().toLowerCase(Locale.ROOT);
        }
        return m.isOutgoing() ? "human" : "peer";
    }

    private static List<MessageRecord> selectActivePeerMessages(
            ReadChatResponse readResponse,
            CacheSession existingSession,
            List<WebhookBurstMessage> burstMessages,
            boolean proactive,
            int effectiveUnreadCount) {
        if (readResponse == null || readResponse.messages() == null || readResponse.messages().isEmpty()) {
            return List.of();
        }
        List<MessageRecord> sorted = readResponse.messages().stream()
                .filter(Objects::nonNull)
                .filter(m -> m.deletedAt() == null)
                .sorted(Comparator.comparingLong(MessageRecord::msgId))
                .toList();

        if (existingSession != null) {
            return sorted.stream()
                    .filter(m -> !existingSession.seenSnapshots().containsKey(m.msgId()))
                    .filter(m -> "peer".equals(resolveOrigin(m)))
                    .toList();
        }

        if (burstMessages != null && !burstMessages.isEmpty()) {
            Set<Long> burstIds = new LinkedHashSet<>();
            for (WebhookBurstMessage bm : burstMessages) {
                if (bm != null) {
                    burstIds.add(bm.msgId());
                }
            }
            return sorted.stream()
                    .filter(m -> burstIds.contains(m.msgId()))
                    .filter(m -> "peer".equals(resolveOrigin(m)))
                    .toList();
        }

        if (!proactive && effectiveUnreadCount > 0) {
            List<MessageRecord> trailing = new ArrayList<>();
            for (int i = sorted.size() - 1; i >= 0 && trailing.size() < effectiveUnreadCount; i--) {
                MessageRecord m = sorted.get(i);
                if (!"peer".equals(resolveOrigin(m))) {
                    break;
                }
                trailing.add(m);
            }
            return trailing.reversed();
        }
        return List.of();
    }

    private Map<Long, MediaArtifact> loadHistoricalAndTurnArtifacts(
            long chatId, List<MessageRecord> messages, Map<Long, MediaArtifact> turnArtifacts) {
        Map<Long, MediaArtifact> merged = new LinkedHashMap<>(turnArtifacts);
        if (mediaArtifactRepository != null && messages != null) {
            for (MessageRecord m : messages) {
                if (m != null
                        && m.deletedAt() == null
                        && m.mediaType() != null
                        && !m.mediaType().isBlank()
                        && !merged.containsKey(m.msgId())) {
                    mediaArtifactRepository.findByChatIdAndMsgId(chatId, m.msgId())
                            .ifPresent(artifact -> merged.put(m.msgId(), artifact));
                }
            }
        }
        return merged;
    }

    private static List<LlmContentPart.ImagePart> collectActiveImages(
            Map<Long, List<LlmContentPart.ImagePart>> byMsgId) {
        if (byMsgId == null || byMsgId.isEmpty()) {
            return List.of();
        }
        List<LlmContentPart.ImagePart> images = new ArrayList<>();
        byMsgId.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> images.addAll(entry.getValue()));
        return images;
    }

    private boolean handlePreLlmEscalationShortCircuit(
            DialogTurnContext context,
            long chatId,
            String displayName,
            ResolvedPolicy policy,
            int unreadCount,
            double typingPatience,
            boolean recentlyInChat,
            CacheSession existingSession,
            InboundMediaPipeline.PreLlmEscalation preLlm,
            DialogClient dialogClient)
            throws InterruptedException {
        if (context.isCancelled() || !context.markCommitted()) {
            context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
            recordContextCancellation(context, clock.instant(), "Turn cancelled");
            return false;
        }
        EscalationRequest req = new EscalationRequest(
                chatId,
                displayName,
                policy,
                unreadCount,
                preLlm.reason(),
                preLlm.summary(),
                null,
                List.of(),
                typingPatience,
                preLlm.thumbnail(),
                recentlyInChat);
        startPhaseEscalating(chatId);
        escalationHandler.handle(req, dialogClient);
        Instant now = clock.instant();
        clearUnresolvedAlerts(chatId);
        String sessionKey = existingSession != null
                ? existingSession.sessionKey()
                : "pre-llm-" + chatId + "-" + UUID.randomUUID().toString().substring(0, 8);
        turnTelemetryRepository.insert(new TurnTelemetry(
                null,
                chatId,
                sessionKey,
                policy.primaryTag(),
                policy.model(),
                policy.cacheTtl().yamlValue(),
                "escalate_to_owner",
                0,
                0,
                0,
                0,
                null,
                0L,
                now,
                null,
                0,
                0,
                null,
                null,
                null,
                null,
                null,
                toJson(List.of("escalate_to_owner"))));
        metrics.recordTurnCompleted(
                policy.primaryTag(),
                policy.model(),
                "escalate_to_owner",
                0,
                0,
                0,
                0,
                0,
                0,
                null,
                null,
                0L);
        log.info(
                "Completed pre-LLM escalation turn chat_id={} session_key={} profile={} model={} terminal_action=escalate_to_owner tool_rounds=0 reason={}",
                chatId,
                sessionKey,
                policy.primaryTag(),
                policy.model(),
                preLlm.reason());
        return true;
    }

    private CacheSession wakeNewSession(
            long chatId,
            String displayName,
            String username,
            String externalPeerId,
            WakeStyleResolution wakeStyle,
            ResolvedPragmaticsProfile resolvedPragmaticsProfile,
            boolean pragmaticsCurationActive,
            Set<String> groundedStickerIds,
            ResolvedPolicy policy,
            List<Directive> activeDirectives,
            List<String> shapedToolNames,
            CacheSession.SessionFingerprint fingerprint,
            ReadChatResponse readResponse,
            List<MessageRecord> activePeerMessages,
            ZoneId zoneId,
            Instant now,
            Map<Long, MediaArtifact> mediaArtifacts,
            Set<Long> activeVisualMsgIds,
            Map<String, String> stickerVisualSummaries,
            List<LlmContentPart.ImagePart> activeImages) {
        StyleProfile styleProfile = wakeStyle == null ? null : wakeStyle.rawStyleProfile();
        ResolvedStyleProfile resolvedStyleProfile = wakeStyle == null ? null : wakeStyle.resolvedStyleProfile();
        PromptAssembler.AssembledBlock assembledBlock1 =
                promptAssembler.buildBlock1WithSpans(promptResources.runtimeRules(), promptResources.ownerProfile());
        String block1 = assembledBlock1.text();
        ContactMemorySnapshot memorySnapshot = memoryProvider
                .loadOnWake(chatId, externalPeerId, policy)
                .orElse(null);
        PolicyOverrideService.PromptPolicyOrigins policyOrigins = resolvePolicyOriginsForWake(chatId, policy);
        PromptAssembler.AssembledBlock assembledBlock2 = promptAssembler.buildBlock2ResolvedWithSpans(
                chatId,
                displayName,
                username,
                policy,
                resolvedStyleProfile,
                resolvedPragmaticsProfile,
                pragmaticsCurationActive,
                memorySnapshot,
                activeDirectives,
                policyOrigins,
                shapedToolNames);
        String block2 = assembledBlock2.text();

        Map<String, LastPromptSnapshotStore.OriginSource> mergedSources = new LinkedHashMap<>();
        Map<String, String> headerFieldOrigins = new LinkedHashMap<>();
        for (String headerField : List.of("model", "mode", "cache_ttl", "reasoning_effort", "toolpack")) {
            PolicyOverrideService.PolicyOrigin fieldOrigin = policyOrigins.fieldOrigins().get(headerField);
            if (fieldOrigin != null) {
                LastPromptSnapshotStore.OriginSource src = new LastPromptSnapshotStore.OriginSource(
                        fieldOrigin.sourceId(), fieldOrigin.label(), fieldOrigin.kind());
                mergedSources.put(src.sourceId(), src);
                headerFieldOrigins.put(headerField, src.sourceId());
            }
        }
        for (LastPromptSnapshotStore.OriginSource src : assembledBlock1.sources()) {
            mergedSources.putIfAbsent(src.sourceId(), src);
        }
        for (LastPromptSnapshotStore.OriginSource src : assembledBlock2.sources()) {
            mergedSources.putIfAbsent(src.sourceId(), src);
        }

        long lastMsgId = 0L;
        Long lastTs = null;
        List<MessageRecord> sortedMessages = new ArrayList<>();
        if (readResponse.messages() != null) {
            for (MessageRecord m : readResponse.messages()) {
                if (m == null) {
                    continue;
                }
                if (m.msgId() > lastMsgId) {
                    lastMsgId = m.msgId();
                }
                if (lastTs == null || m.timestamp() > lastTs) {
                    lastTs = m.timestamp();
                }
                if (m.deletedAt() == null) {
                    sortedMessages.add(m);
                }
            }
        }
        sortedMessages.sort(Comparator.comparingLong(MessageRecord::msgId));

        Set<String> sessionStickers = shapedToolNames.contains(ToolpackShaper.SEND_STICKER_TOOL)
                ? groundedStickerIds
                : Set.of();
        int coldStartMultiturnOwnerTurns =
                policyResolver.catalogProvider().current().defaults().coldStartMultiturnOwnerTurns();

        Map<Long, CacheSession.MessageSnapshot> snapshots = new LinkedHashMap<>();
        List<LlmMessage> initialMessages = new ArrayList<>();
        Long windowStartMsgId = null;

        if (!sortedMessages.isEmpty()) {
            // ADR 0003 §1, ADR 0014 §6: render bounded-tail multi-turn cold-start history and trim older messages
            // to fit initial_history_budget_tokens while preserving active-turn/unread messages.
            int maxStartIndex = sortedMessages.size() - 1;
            if (activePeerMessages != null && !activePeerMessages.isEmpty()) {
                Set<Long> activeIds = new LinkedHashSet<>();
                for (MessageRecord active : activePeerMessages) {
                    if (active != null) {
                        activeIds.add(active.msgId());
                    }
                }
                for (int i = 0; i < sortedMessages.size(); i++) {
                    if (activeIds.contains(sortedMessages.get(i).msgId())) {
                        maxStartIndex = i;
                        break;
                    }
                }
            }

            List<MessageRecord> keptMessages = sortedMessages;
            List<LlmMessage> candidateHistory = promptAssembler.renderColdStartHistory(
                    sortedMessages,
                    snapshots,
                    zoneId,
                    mediaArtifacts,
                    activeVisualMsgIds,
                    stickerVisualSummaries,
                    shapedToolNames,
                    sessionStickers,
                    coldStartMultiturnOwnerTurns);

            int budget = policy.initialHistoryBudgetTokens();
            if (CacheSession.estimateMessages(candidateHistory) > budget && maxStartIndex > 0) {
                int low = 1;
                int high = maxStartIndex;
                int bestIdx = maxStartIndex;
                List<LlmMessage> bestHistory = null;
                Map<Long, CacheSession.MessageSnapshot> bestSnapshots = null;
                while (low <= high) {
                    int mid = (low + high) >>> 1;
                    List<MessageRecord> candidate = sortedMessages.subList(mid, sortedMessages.size());
                    Map<Long, CacheSession.MessageSnapshot> candidateSnaps = new LinkedHashMap<>();
                    List<LlmMessage> sliceHistory = promptAssembler.renderColdStartHistory(
                            candidate,
                            candidateSnaps,
                            zoneId,
                            mediaArtifacts,
                            activeVisualMsgIds,
                            stickerVisualSummaries,
                            shapedToolNames,
                            sessionStickers,
                            coldStartMultiturnOwnerTurns);
                    if (CacheSession.estimateMessages(sliceHistory) <= budget) {
                        bestIdx = mid;
                        bestHistory = sliceHistory;
                        bestSnapshots = candidateSnaps;
                        high = mid - 1;
                    } else {
                        low = mid + 1;
                    }
                }
                keptMessages = sortedMessages.subList(bestIdx, sortedMessages.size());
                if (bestHistory == null) {
                    bestSnapshots = new LinkedHashMap<>();
                    bestHistory = promptAssembler.renderColdStartHistory(
                            keptMessages,
                            bestSnapshots,
                            zoneId,
                            mediaArtifacts,
                            activeVisualMsgIds,
                            stickerVisualSummaries,
                            shapedToolNames,
                            sessionStickers,
                            coldStartMultiturnOwnerTurns);
                }
                candidateHistory = bestHistory;
                snapshots = bestSnapshots;
            }
            initialMessages.addAll(candidateHistory);
            windowStartMsgId = keptMessages.getFirst().msgId();
        }

        if (!activeImages.isEmpty()) {
            if (!initialMessages.isEmpty() && initialMessages.getLast().role() == LlmMessage.Role.USER) {
                LlmMessage lastUser = initialMessages.removeLast();
                List<LlmContentPart> combinedParts = new ArrayList<>(lastUser.parts());
                combinedParts.addAll(activeImages);
                initialMessages.add(new LlmMessage(LlmMessage.Role.USER, combinedParts, false, null));
            } else {
                initialMessages.add(new LlmMessage(LlmMessage.Role.USER, List.copyOf(activeImages), false, null));
            }
        }

        String stickySessionId = "tg-chat-" + chatId;
        String sessionKey = stickySessionId + "-" + UUID.randomUUID().toString().substring(0, 8);
        return new CacheSession(
                chatId,
                sessionKey,
                stickySessionId,
                fingerprint,
                styleProfile,
                sessionStickers,
                block1,
                assembledBlock1.spans(),
                block2,
                assembledBlock2.spans(),
                List.copyOf(mergedSources.values()),
                headerFieldOrigins,
                windowStartMsgId,
                lastMsgId,
                lastTs,
                snapshots,
                initialMessages,
                now);
    }

    private PolicyOverrideService.PromptPolicyOrigins resolvePolicyOriginsForWake(long chatId, ResolvedPolicy policy) {
        if (policyOverrideService == null) {
            return PolicyOverrideService.PromptPolicyOrigins.fromBaseline(policy);
        }
        List<String> effectiveTags = new ArrayList<>();
        if (policy.primaryTag() != null && !"untagged".equals(policy.primaryTag())) {
            effectiveTags.add(policy.primaryTag());
        }
        effectiveTags.addAll(policy.appliedModifiers());
        return policyOverrideService.resolvePromptPolicyOrigins(chatId, effectiveTags);
    }

    private void reconcileWarmSession(
            CacheSession session,
            ReadChatResponse readResponse,
            ZoneId zoneId,
            Map<Long, MediaArtifact> mediaArtifacts,
            Set<Long> activeVisualMsgIds,
            Map<String, String> stickerVisualSummaries,
            List<LlmContentPart.ImagePart> activeImages) {
        String deltaText = promptAssembler.renderHistoryChunk(
                readResponse.messages(),
                session.seenSnapshots(),
                session.lastTimestampSec(),
                zoneId,
                false,
                mediaArtifacts,
                activeVisualMsgIds,
                stickerVisualSummaries);
        if (!deltaText.isEmpty() || !activeImages.isEmpty()) {
            List<LlmContentPart> parts = new ArrayList<>();
            if (!deltaText.isEmpty()) {
                parts.add(new LlmContentPart.TextPart(deltaText));
            }
            parts.addAll(activeImages);
            session.appendHistoryMessage(new LlmMessage(LlmMessage.Role.USER, parts, false, null));
        }
        for (MessageRecord m : readResponse.messages()) {
            session.advanceWatermark(m.msgId(), m.timestamp());
        }
    }

    private AbortedDraftSummary resolveNewlySurfacedAbort(
            long chatId,
            AbortedDraftSummary webhookAbort,
            AbortedDraftSummary readChatAbort,
            Instant now) {
        AbortedDraftSummary candidate = webhookAbort != null ? webhookAbort : readChatAbort;
        if (candidate == null || candidate.jobId() == null || candidate.jobId().isBlank()) {
            return null;
        }
        int inserted = surfacedAbortRepository.recordIfAbsent(candidate.jobId(), chatId, now);
        return inserted > 0 ? candidate : null;
    }

    private void executeTurnLoop(
            DialogTurnContext context,
            CacheSession session,
            ResolvedPolicy policy,
            TurnTarget target,
            int unreadCount,
            List<WebhookBurstMessage> burstMessages,
            List<LlmToolDefinition> toolDefs,
            String block4Suffix,
            boolean earlyReadSent,
            boolean earlyReadAlreadyReadInChat,
            Instant earlyTypingStartedAt,
            Double earlyTypingDelaySec,
            DialogClient dialogClient)
            throws InterruptedException {
        List<PromptBlock> systemBlocks = List.of(
                new PromptBlock(session.block1Text(), true),
                new PromptBlock(session.block2Text(), true));

        List<LlmMessage> workingHistory = new ArrayList<>(session.appendOnlyHistory());
        List<LlmMessage> committedDelta = new ArrayList<>();
        List<CommittedWrite> committedWritesInTurn = new ArrayList<>();
        LlmUsage totalUsage = LlmUsage.ZERO;
        long totalLatencyMs = 0L;
        int toolRounds = 0;
        int lastRoundInputTokens = 0;
        String terminalAction = "noop";
        String noopReason = null;
        boolean abortedByTakeover = false;
        boolean escalationCalled = false;
        Double holdInChatSec = null;
        String pacingDwell = null;
        Double pacingPatience = null;
        Boolean pacingLlmClassified = null;
        Double turnClassifiedPatience = null;
        int maxRounds = Math.max(1, runnerProperties.getMaxToolRounds());

        Instant remainingEarlyTypingStartedAt = earlyTypingStartedAt;
        Double remainingEarlyTypingDelaySec = earlyTypingDelaySec;
        List<LlmMessage> lastRoundBlock3History = null;
        for (int round = 0; round < maxRounds; round++) {
            if (context.isCancelled()) {
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }
            lastRoundBlock3History = List.copyOf(workingHistory);
            List<LlmMessage> requestMessages = assembleRequestMessages(workingHistory, block4Suffix);
            LlmRequest request = new LlmRequest(
                    context.chatId(),
                    session.stickySessionId(),
                    policy.model(),
                    policy.cacheTtl(),
                    policy.reasoningEffort(),
                    toolDefs,
                    systemBlocks,
                    requestMessages,
                    null,
                    null);

            startPhaseCallingLlm(context.chatId(), round + 1);
            LlmResponse response = llmRouter.complete(request);
            toolRounds++;
            totalUsage = totalUsage.plus(response.usage());
            totalLatencyMs += response.latencyMs();
            lastRoundInputTokens = response.usage().totalInputTokens();

            if (context.isCancelled()) {
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }

            if (!response.hasToolCalls()) {
                if (!committedWritesInTurn.isEmpty()) {
                    // ADR 0016 §2: Never degrade already-committed writes to noop on a trailing text-only round.
                    terminalAction = resolveCommittedTerminalAction(committedWritesInTurn);
                } else {
                    // Safe fail-closed default: plain assistant prose is never auto-sent to Telegram.
                    terminalAction = "noop";
                    noopReason = "no_tool_calls";
                }
                break;
            }

            List<LlmToolCall> calls = response.toolCalls();
            List<LlmContentPart> assistantParts = new ArrayList<>();
            if (response.textContent() != null && !response.textContent().isBlank()) {
                assistantParts.add(new LlmContentPart.TextPart(response.textContent()));
            }
            for (LlmToolCall call : calls) {
                assistantParts.add(new LlmContentPart.ToolUsePart(
                        call.id(), call.name(), call.arguments(), call.thoughtSignature(), false));
            }
            LlmMessage assistantMsg = new LlmMessage(
                    LlmMessage.Role.ASSISTANT, assistantParts, false, response.reasoningContent());

            LlmContentPart.ToolResultPart[] resultSlots = new LlmContentPart.ToolResultPart[calls.size()];
            boolean turnFinished = false;

            int firstActionIdx = 0;
            while (firstActionIdx < calls.size()) {
                String name = calls.get(firstActionIdx).name();
                if (isWriteTool(name) || isExclusiveControlTerminal(name)) {
                    break;
                }
                firstActionIdx++;
            }

            // 1. Execute any leading non-terminal tool calls sequentially before write/terminal actions.
            for (int i = 0; i < firstActionIdx; i++) {
                if (context.isCancelled()) {
                    context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                    recordContextCancellation(context, clock.instant(), "Turn cancelled");
                    return;
                }
                LlmToolCall call = calls.get(i);
                startPhaseExecutingTool(context.chatId(), call.name());
                ToolExecutionOutcome outcome = executeNonTerminalToolCall(call, session, target, dialogClient);
                resultSlots[i] = new LlmContentPart.ToolResultPart(
                        call.id(), call.name(), outcome.resultJson(), outcome.isError());
            }

            if (firstActionIdx < calls.size()) {
                LlmToolCall firstAction = calls.get(firstActionIdx);
                int tailSize = calls.size() - firstActionIdx;

                if (isExclusiveControlTerminal(firstAction.name())) {
                    if (tailSize > 1) {
                        // ADR 0016 §2: Exclusive control terminals cannot be mixed with other terminal/write tools.
                        String mixError = buildExclusiveMixingError(
                                firstAction.name(), !committedWritesInTurn.isEmpty());
                        for (int i = firstActionIdx; i < calls.size(); i++) {
                            LlmToolCall c = calls.get(i);
                            resultSlots[i] = new LlmContentPart.ToolResultPart(c.id(), c.name(), mixError, true);
                        }
                    } else if ("noop".equals(firstAction.name()) && !committedWritesInTurn.isEmpty()) {
                        // ADR 0016 §2: Retry round yielding noop after committed writes ends cleanly on those writes.
                        String reason = Objects.requireNonNullElse(asString(firstAction.arguments().get("reason")), "");
                        resultSlots[firstActionIdx] = new LlmContentPart.ToolResultPart(
                                firstAction.id(),
                                firstAction.name(),
                                toJson(orderedMap("status", "noop", "reason", reason)),
                                false);
                        terminalAction = resolveCommittedTerminalAction(committedWritesInTurn);
                        turnFinished = true;
                    } else if ("save_shadow_draft".equals(firstAction.name()) && !committedWritesInTurn.isEmpty()) {
                        resultSlots[firstActionIdx] = new LlmContentPart.ToolResultPart(
                                firstAction.id(),
                                firstAction.name(),
                                buildEarlierQueuedError(
                                        "save_shadow_draft cannot be called after write tools were already committed in this turn",
                                        committedWritesInTurn.size()),
                                true);
                    } else {
                        startPhaseExecutingTool(context.chatId(), firstAction.name());
                        ToolExecutionOutcome outcome = executeExclusiveControlCall(
                                context, firstAction, policy, target, unreadCount, burstMessages, dialogClient);
                        if (outcome.abortedByPreemption()) {
                            context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                            recordContextCancellation(context, clock.instant(), "Turn cancelled");
                            return;
                        }
                        resultSlots[firstActionIdx] = new LlmContentPart.ToolResultPart(
                                firstAction.id(), firstAction.name(), outcome.resultJson(), outcome.isError());
                        if ("escalate_to_owner".equals(outcome.terminalAction())) {
                            escalationCalled = true;
                        }
                        if (outcome.abortedByTakeover()) {
                            terminalAction = outcome.terminalAction();
                            abortedByTakeover = true;
                            turnFinished = true;
                        } else if (outcome.terminal()) {
                            terminalAction = outcome.terminalAction();
                            if (outcome.noopReason() != null) {
                                noopReason = outcome.noopReason();
                            }
                            turnFinished = true;
                        }
                    }
                } else {
                    // 2. Composable write batch (ADR 0016 §2–§3).
                    String mixedExclusive = findMixedExclusiveTerminal(calls, firstActionIdx);
                    if (mixedExclusive != null) {
                        // Reject mixing writes with escalate_to_owner or save_shadow_draft before committing anything.
                        String mixError = buildExclusiveMixingError(
                                mixedExclusive, !committedWritesInTurn.isEmpty());
                        for (int i = firstActionIdx; i < calls.size(); i++) {
                            LlmToolCall c = calls.get(i);
                            resultSlots[i] = new LlmContentPart.ToolResultPart(c.id(), c.name(), mixError, true);
                        }
                    } else {
                        // Strip trailing noop calls cleanly without cancelling or blocking writes (ADR 0016 §2).
                        int writeEndIdx = calls.size();
                        while (writeEndIdx > firstActionIdx && "noop".equals(calls.get(writeEndIdx - 1).name())) {
                            writeEndIdx--;
                        }

                        // Strict-prefix deduplication against committedWritesInTurn (ADR 0016 §2).
                        int maxDedup = Math.min(writeEndIdx - firstActionIdx, committedWritesInTurn.size());
                        int dedupCount = 0;
                        while (dedupCount < maxDedup) {
                            LlmToolCall dupCandidate = calls.get(firstActionIdx + dedupCount);
                            WriteValidationResult validated = validateWriteCall(dupCandidate, session);
                            CommittedWrite prior = committedWritesInTurn.get(dedupCount);
                            if (validated.spec() == null
                                    || !prior.toolName().equals(validated.spec().toolName())
                                    || !prior.canonicalArgsKey().equals(validated.spec().canonicalArgsKey())) {
                                break;
                            }
                            dedupCount++;
                        }
                        for (int d = 0; d < dedupCount; d++) {
                            LlmToolCall dupCall = calls.get(firstActionIdx + d);
                            CommittedWrite prior = committedWritesInTurn.get(d);
                            resultSlots[firstActionIdx + d] = new LlmContentPart.ToolResultPart(
                                    dupCall.id(),
                                    dupCall.name(),
                                    toJson(orderedMap(
                                            "status", "already_queued",
                                            "deduplicated", true,
                                            "job_id", prior.jobId())),
                                    false);
                        }

                        int netStartIdx = firstActionIdx + dedupCount;
                        int netCount = writeEndIdx - netStartIdx;
                        if (netCount == 0) {
                            // All writes were deduplicated (plus optional trailing noop): end cleanly on committed writes.
                            fillTrailingNoopResults(calls, writeEndIdx, resultSlots);
                            terminalAction = resolveCommittedTerminalAction(committedWritesInTurn);
                            turnFinished = true;
                        } else {
                            // Hybrid prefix pre-validation across 0..netCount-1 (ADR 0016 §2).
                            List<ValidatedWriteSpec> validSpecs = new ArrayList<>(netCount);
                            String firstValidationError = null;
                            for (int j = 0; j < netCount; j++) {
                                LlmToolCall writeCall = calls.get(netStartIdx + j);
                                if (!isWriteTool(writeCall.name())) {
                                    firstValidationError = "Tool '" + writeCall.name()
                                            + "' cannot follow write tools in the same batch";
                                    break;
                                }
                                if (committedWritesInTurn.size() + j >= MAX_WRITES_PER_TURN) {
                                    firstValidationError = "Per-turn write limit (" + MAX_WRITES_PER_TURN
                                            + ") reached; do not emit more than " + MAX_WRITES_PER_TURN
                                            + " writes in a single turn";
                                    break;
                                }
                                WriteValidationResult validated = validateWriteCall(writeCall, session);
                                if (validated.errorMessage() != null) {
                                    firstValidationError = validated.errorMessage();
                                    break;
                                }
                                validSpecs.add(validated.spec());
                            }

                            int prefixCount = validSpecs.size();
                            if (prefixCount == 0) {
                                String errorJson = !committedWritesInTurn.isEmpty()
                                        ? buildEarlierQueuedError(firstValidationError, committedWritesInTurn.size())
                                        : toJson(Map.of("error", firstValidationError));
                                LlmToolCall failedCall = calls.get(netStartIdx);
                                resultSlots[netStartIdx] = new LlmContentPart.ToolResultPart(
                                        failedCall.id(), failedCall.name(), errorJson, true);
                                fillSkippedErrors(
                                        calls,
                                        netStartIdx + 1,
                                        writeEndIdx,
                                        !committedWritesInTurn.isEmpty(),
                                        resultSlots);
                                fillTrailingNoopResults(calls, writeEndIdx, resultSlots);
                            } else {
                                boolean completeBatch = (prefixCount == netCount);

                                // Pre-commit freshness check only before first write commitment in the turn (ADR 0016 §2).
                                if (!context.isCommitted()) {
                                    if (context.isCancelled() || hasPendingBurst(target.chatId())) {
                                        context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                                        recordContextCancellation(context, clock.instant(), "Turn cancelled");
                                        return;
                                    }
                                } else if (context.isCancelled()) {
                                    context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                                    recordContextCancellation(context, clock.instant(), "Turn cancelled");
                                    return;
                                }

                                // Single turn-level cumulative pacing & TurnPacingClassifier (ADR 0016 §3).
                                BatchPacingPlan pacingPlan = planBatchPacing(
                                        validSpecs, session, policy, target, turnClassifiedPatience);
                                if (pacingPlan.classifiedPatience() != null) {
                                    turnClassifiedPatience = pacingPlan.classifiedPatience();
                                }

                                // Acquire commit lock once before the first write of the turn; never preempt on burst once committed.
                                if (!context.isCommitted()) {
                                    if (context.isCancelled()
                                            || hasPendingBurst(target.chatId())
                                            || !context.markCommitted()
                                            || hasPendingBurst(target.chatId())) {
                                        context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                                        recordContextCancellation(context, clock.instant(), "Turn cancelled");
                                        return;
                                    }
                                } else if (context.isCancelled()) {
                                    context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                                    recordContextCancellation(context, clock.instant(), "Turn cancelled");
                                    return;
                                }

                                Double batchHoldInChatSec = null;
                                Double batchOfflineDelaySec = null;
                                if (pacingPlan.hasFocusUpdates()) {
                                    double nextFocus = focusPacingEngine.recordOutboundBatch(
                                            policy,
                                            target.chatId(),
                                            pacingPlan.hasSendMessage(),
                                            pacingPlan.dwellBoost(),
                                            pacingPlan.stickerCount(),
                                            pacingPlan.ackCount(),
                                            clock.instant());
                                    batchHoldInChatSec = focusPacingEngine.sampleHoldInChatSec(policy, nextFocus);
                                    batchOfflineDelaySec = focusPacingEngine.sampleOfflineDelaySec(policy, nextFocus);
                                }

                                boolean midBatchRpcError = false;
                                for (int j = 0; j < prefixCount; j++) {
                                    if (context.isCancelled()) {
                                        context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                                        recordContextCancellation(context, clock.instant(), "Turn cancelled");
                                        return;
                                    }
                                    LlmToolCall writeCall = calls.get(netStartIdx + j);
                                    ValidatedWriteSpec spec = validSpecs.get(j);
                                    startPhaseExecutingTool(context.chatId(), writeCall.name());

                                    boolean isFirstWriteOfTurn = committedWritesInTurn.isEmpty();
                                    boolean isFinalWriteOfCompleteBatch = completeBatch && (j == prefixCount - 1);
                                    // ADR 0016 §3: 5.0s bridge hold on intermediate writes and retry-entering tail;
                                    // survival-sampled hold & offline delay exclusively on the final write of a complete batch.
                                    Double jobHoldSec = isFinalWriteOfCompleteBatch
                                            ? batchHoldInChatSec
                                            : BRIDGE_HOLD_IN_CHAT_SEC;
                                    Double jobOfflineSec = isFinalWriteOfCompleteBatch ? batchOfflineDelaySec : null;
                                    Double jobTypingCreditSec = (isFirstWriteOfTurn
                                                    && spec instanceof ValidatedWriteSpec.SendMessage)
                                            ? computeInChatTypingCreditSec(
                                                    remainingEarlyTypingStartedAt,
                                                    remainingEarlyTypingDelaySec,
                                                    clock.instant())
                                            : null;
                                    // Cancel early-read typing credit as soon as the first write of the turn fires.
                                    remainingEarlyTypingStartedAt = null;
                                    remainingEarlyTypingDelaySec = null;

                                    try {
                                        OutboundJobQueuedResponse queued = executeValidatedWrite(
                                                spec,
                                                target.chatId(),
                                                isFirstWriteOfTurn,
                                                pacingPlan.effectivePatience(),
                                                jobHoldSec,
                                                jobOfflineSec,
                                                jobTypingCreditSec,
                                                dialogClient);
                                        lastVisibleActionByChat.put(target.chatId(), clock.instant());
                                        String jobId = (queued != null && queued.jobId() != null) ? queued.jobId() : "";
                                        committedWritesInTurn.add(new CommittedWrite(
                                                spec.toolName(), spec.canonicalArgsKey(), jobId));
                                        resultSlots[netStartIdx + j] = new LlmContentPart.ToolResultPart(
                                                writeCall.id(), writeCall.name(), toJson(queued), false);

                                        if (supportsHoldParams(spec)) {
                                            holdInChatSec = jobHoldSec;
                                        }
                                        if (pacingPlan.pacingDwell() != null) {
                                            pacingDwell = pacingPlan.pacingDwell();
                                        }
                                        if (pacingPlan.effectivePatience() != null && supportsPatienceParam(spec)) {
                                            pacingPatience = pacingPlan.effectivePatience();
                                        }
                                        if (pacingPlan.pacingLlmClassified() != null) {
                                            pacingLlmClassified = pacingPlan.pacingLlmClassified();
                                        }
                                    } catch (TgCadenceToolException ex) {
                                        if (ex.isSilentAbort()) {
                                            focusPacingEngine.resetOnTakeover(target.chatId());
                                            log.info(
                                                    "Cleanly aborting turn for chat_id={} due to [{}]",
                                                    target.chatId(),
                                                    ex.reason().code());
                                            terminalAction = "aborted_human_takeover";
                                            abortedByTakeover = true;
                                            turnFinished = true;
                                            break;
                                        }
                                        if (ex.reason() != WritePolicyReason.UNKNOWN) {
                                            String action = "aborted_" + ex.reason().code();
                                            log.info(
                                                    "Stopping turn for chat_id={} due to write policy reason={}",
                                                    target.chatId(),
                                                    ex.reason().code());
                                            terminalAction = action;
                                            abortedByTakeover = true;
                                            turnFinished = true;
                                            break;
                                        }
                                        String rpcErrorJson = !committedWritesInTurn.isEmpty()
                                                ? buildEarlierQueuedError(ex.getMessage(), committedWritesInTurn.size())
                                                : toJson(Map.of("error", Objects.requireNonNullElse(ex.getMessage(), "Tool execution failed")));
                                        resultSlots[netStartIdx + j] = new LlmContentPart.ToolResultPart(
                                                writeCall.id(), writeCall.name(), rpcErrorJson, true);
                                        fillSkippedErrors(
                                                calls,
                                                netStartIdx + j + 1,
                                                writeEndIdx,
                                                !committedWritesInTurn.isEmpty(),
                                                resultSlots);
                                        fillTrailingNoopResults(calls, writeEndIdx, resultSlots);
                                        midBatchRpcError = true;
                                        break;
                                    }
                                }

                                if (!abortedByTakeover && !midBatchRpcError) {
                                    fillTrailingNoopResults(calls, writeEndIdx, resultSlots);
                                    if (completeBatch) {
                                        terminalAction = resolveCommittedTerminalAction(committedWritesInTurn);
                                        turnFinished = true;
                                    } else {
                                        // 1 <= P < M: tell the model earlier writes are queued and allow round r+1 retry.
                                        LlmToolCall failedCall = calls.get(netStartIdx + prefixCount);
                                        resultSlots[netStartIdx + prefixCount] = new LlmContentPart.ToolResultPart(
                                                failedCall.id(),
                                                failedCall.name(),
                                                buildEarlierQueuedError(
                                                        firstValidationError, committedWritesInTurn.size()),
                                                true);
                                        fillSkippedErrors(
                                                calls,
                                                netStartIdx + prefixCount + 1,
                                                writeEndIdx,
                                                true,
                                                resultSlots);
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (!abortedByTakeover) {
                LlmMessage toolResultMsg = new LlmMessage(
                        LlmMessage.Role.TOOL_RESULT, List.copyOf(Arrays.asList(resultSlots)), false, null);
                workingHistory.add(assistantMsg);
                workingHistory.add(toolResultMsg);
                committedDelta.add(assistantMsg);
                committedDelta.add(toolResultMsg);
            }

            if (turnFinished) {
                break;
            }
        }

        // ADR 0004 §2, §4: Hard runner fallback into Mode 1 Silent Escalation if LLM failed to call escalate_to_owner.
        if (target.pendingEscalation() != null
                && !escalationCalled
                && !abortedByTakeover) {
            if (context.isCancelled() || !context.markCommitted()) {
                context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                recordContextCancellation(context, clock.instant(), "Turn cancelled");
                return;
            }
            InboundMediaPipeline.PendingSoftStallEscalation pending = target.pendingEscalation();
            EscalationRequest fallbackReq = new EscalationRequest(
                    target.chatId(),
                    target.displayName(),
                    policy,
                    unreadCount,
                    pending.reason(),
                    pending.summary(),
                    null,
                    List.of(),
                    target.typingPatience(),
                    pending.thumbnail(),
                    false);
            startPhaseEscalating(target.chatId());
            escalationHandler.handle(fallbackReq, dialogClient);
            terminalAction = "escalate_to_owner";
        } else if (!abortedByTakeover && !escalationCalled && !committedWritesInTurn.isEmpty()) {
            // ADR 0016 §2: Ensure exhausted retry rounds never downgrade committed writes to noop.
            terminalAction = resolveCommittedTerminalAction(committedWritesInTurn);
        }

        if (!context.isCommitted()
                && (context.isCancelled() || hasPendingBurst(target.chatId()))) {
            // ADR 0005 §1: Preserve viewport and CacheSession if preempted before any terminal commit.
            context.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
            recordContextCancellation(context, clock.instant(), "Turn cancelled");
            return;
        }

        // ADR 0005 §1, §3: Trim pre-LLM mark_as_read headroom hold immediately if the turn resolved to noop.
        if (earlyReadSent
                && "noop".equals(terminalAction)
                && committedWritesInTurn.isEmpty()
                && !abortedByTakeover
                && !context.isCancelled()
                && !hasPendingBurst(target.chatId())) {
            trimEarlyReadHoldSafely(policy, target.chatId(), earlyReadAlreadyReadInChat, dialogClient);
        }

        List<String> executedActions;
        if (!committedWritesInTurn.isEmpty()) {
            List<String> list = new ArrayList<>(committedWritesInTurn.size() + 1);
            for (CommittedWrite cw : committedWritesInTurn) {
                list.add(cw.toolName());
            }
            if (escalationCalled || abortedByTakeover) {
                list.add(terminalAction);
            }
            executedActions = List.copyOf(list);
        } else {
            executedActions = List.of(terminalAction);
        }
        String executedActionsJson = toJson(executedActions);

        // Persist strictly append-only Block 3 additions into CacheSession (Block 4 volatile suffix is never persisted).
        for (LlmMessage deltaMsg : committedDelta) {
            session.appendHistoryMessage(deltaMsg);
        }
        Instant completedAt = clock.instant();
        if (promptSnapshotStore != null && lastRoundBlock3History != null && toolRounds > 0) {
            // ADR 0007 §7, ADR 0016 §4: Record bounded in-memory final-round 4-block snapshot with executed_actions.
            promptSnapshotStore.put(LastPromptSnapshotStore.capture(
                    context.chatId(),
                    completedAt,
                    session.sessionKey(),
                    policy,
                    toolDefs,
                    session.block1Text(),
                    session.block1Spans(),
                    session.block2Text(),
                    session.block2Spans(),
                    lastRoundBlock3History,
                    block4Suffix,
                    session.originSources(),
                    session.fieldOrigins(),
                    toolRounds,
                    terminalAction,
                    executedActions,
                    totalUsage,
                    jsonMapper));
        }
        session.recordTurnCompleted(completedAt, lastRoundInputTokens);
        if (abortedByTakeover) {
            if ("aborted_human_takeover".equals(terminalAction)) {
                // ADR 0010 §2: Benign human takeover abort routes to interruption, not error.
                recordTurnInterruption(
                        context.chatId(),
                        "human_takeover",
                        "Aborted: owner active in chat (human takeover)",
                        completedAt);
            } else if ("aborted_new_message".equals(terminalAction)) {
                recordTurnInterruption(
                        context.chatId(),
                        "aborted_new_message",
                        "Aborted: newer peer message arrived",
                        completedAt);
            } else {
                recordTurnError(context.chatId(), terminalAction, "Aborted: " + terminalAction, completedAt);
            }
        } else {
            // ADR 0010 §2: Clean turn completion (sent, noop, shadow_draft, escalated) clears unresolved
            // top-level banners while keeping recent_events history intact.
            clearUnresolvedAlerts(context.chatId());
            if ("noop".equals(terminalAction)) {
                String effectiveNoopReason = noopReason != null
                        ? noopReason
                        : (toolRounds >= maxRounds ? "max_tool_rounds_exhausted" : "unspecified");
                recordTurnNoop(context.chatId(), effectiveNoopReason, completedAt);
            }
        }
        double focusAfter = focusPacingEngine.currentFocus(policy, context.chatId(), completedAt);

        turnTelemetryRepository.insert(new TurnTelemetry(
                null,
                context.chatId(),
                session.sessionKey(),
                policy.primaryTag(),
                policy.model(),
                policy.cacheTtl().yamlValue(),
                terminalAction,
                totalUsage.inputTokens(),
                totalUsage.outputTokens(),
                totalUsage.cacheCreationInputTokens(),
                totalUsage.cacheReadInputTokens(),
                totalUsage.costRub(),
                totalLatencyMs,
                completedAt,
                totalUsage.costUsd(),
                totalUsage.reasoningTokens(),
                toolRounds,
                focusAfter,
                holdInChatSec,
                pacingDwell,
                pacingPatience,
                pacingLlmClassified,
                executedActionsJson));

        metrics.recordTurnCompleted(
                policy.primaryTag(),
                policy.model(),
                terminalAction,
                toolRounds,
                totalUsage.inputTokens(),
                totalUsage.outputTokens(),
                totalUsage.cacheCreationInputTokens(),
                totalUsage.cacheReadInputTokens(),
                totalUsage.reasoningTokens(),
                totalUsage.costUsd(),
                totalUsage.costRub(),
                totalLatencyMs);

        log.info(
                "Completed dialog turn chat_id={} session_key={} profile={} model={} terminal_action={} "
                        + "tool_rounds={} input_tokens={} cache_read_tokens={} output_tokens={} "
                        + "reasoning_tokens={} cost_usd={} latency_ms={} focus_after={} hold_in_chat_sec={}",
                context.chatId(),
                session.sessionKey(),
                policy.primaryTag(),
                policy.model(),
                terminalAction,
                toolRounds,
                totalUsage.inputTokens(),
                totalUsage.cacheReadInputTokens(),
                totalUsage.outputTokens(),
                totalUsage.reasoningTokens(),
                totalUsage.costUsd() != null ? String.format(Locale.ROOT, "%.6f", totalUsage.costUsd()) : "null",
                totalLatencyMs,
                String.format(Locale.ROOT, "%.3f", focusAfter),
                holdInChatSec != null ? String.format(Locale.ROOT, "%.2f", holdInChatSec) : "null");
    }

    /**
     * Marks the trailing stable Block 3 entry with {@code cacheBreakpoint = true} (Breakpoint 3) and appends
     * Block 4 as a separate uncached trailing user entry so Block 3 stays byte-identical across turns (ADR 0003 §1).
     */
    private static List<LlmMessage> assembleRequestMessages(List<LlmMessage> block3History, String block4Suffix) {
        List<LlmMessage> result = new ArrayList<>(block3History.size() + 1);
        for (int i = 0; i < block3History.size(); i++) {
            boolean isBreakpoint = (i == block3History.size() - 1);
            result.add(block3History.get(i).withCacheBreakpoint(isBreakpoint));
        }
        result.add(LlmMessage.userText(block4Suffix));
        return result;
    }

    private ToolExecutionOutcome executeNonTerminalToolCall(
            LlmToolCall call,
            CacheSession session,
            TurnTarget target,
            DialogClient dialogClient) {
        Map<String, Object> args = call.arguments() == null ? Map.of() : call.arguments();
        try {
            return switch (call.name()) {
                case "read_chat" -> {
                    ReadChatResponse resp = dialogClient.readChat(
                            asInteger(args.get("limit")),
                            asLong(args.get("before_msg_id")),
                            asLong(args.get("around_msg_id")),
                            asLong(args.get("after_msg_id")));
                    // ADR 0014 §6: render mid-turn read_chat in Block 3's compact enriched line format.
                    Map<Long, MediaArtifact> readArtifacts =
                            loadHistoricalAndTurnArtifacts(target.chatId(), resp.messages(), Map.of());
                    Map<String, String> readStickerVisuals = loadStickerVisualSummaries(resp.messages());
                    String compact = promptAssembler.renderReadChatCompact(
                            resp, runnerProperties.resolvedZoneId(), readArtifacts, readStickerVisuals);
                    yield ToolExecutionOutcome.nonTerminal(compact);
                }
                case "search_chat_history" -> {
                    String query = asString(args.get("query"));
                    if (query == null || query.isBlank()) {
                        yield ToolExecutionOutcome.error("{\"error\":\"query is required\"}");
                    }
                    SearchChatHistoryResponse resp = dialogClient.searchChatHistory(query, asInteger(args.get("limit")));
                    yield ToolExecutionOutcome.nonTerminal(toJson(resp));
                }
                case "recall_memory" -> {
                    String question = asString(args.get("question"));
                    if (question == null || question.isBlank()) {
                        yield ToolExecutionOutcome.error("{\"error\":\"question is required\"}");
                    }
                    if (!memoryProvider.isAvailable()) {
                        yield ToolExecutionOutcome.error(toJson(Map.of("error", "recall_memory is disabled or not configured")));
                    }
                    ResolvedPolicy activePolicy = resolvePolicy(target.chatId(), resolveSettings(target.chatId()));
                    String answer = memoryProvider.recallMemory(
                            target.chatId(), target.externalPeerId(), activePolicy, question);
                    yield ToolExecutionOutcome.nonTerminal(toJson(Map.of("answer", answer)));
                }
                case "record_directive_outcome" -> handleRecordDirectiveOutcome(args, session, target);
                case "list_jailed_docs" -> {
                    if (!jailedDocumentStore.isAvailable()) {
                        yield ToolExecutionOutcome.error(toJson(Map.of("error", "Document jail is not configured or unavailable")));
                    }
                    try {
                        JailedDocumentStore.JailedDocListResult result = jailedDocumentStore.listDocs();
                        yield ToolExecutionOutcome.nonTerminal(toJson(result));
                    } catch (JailedDocumentException ex) {
                        yield ToolExecutionOutcome.error(toJson(Map.of("error", ex.getMessage())));
                    }
                }
                case "read_jailed_doc" -> {
                    String path = asString(args.get("path"));
                    if (path == null || path.isBlank()) {
                        yield ToolExecutionOutcome.error(toJson(Map.of("error", "path is required")));
                    }
                    if (!jailedDocumentStore.isAvailable()) {
                        yield ToolExecutionOutcome.error(toJson(Map.of("error", "Document jail is not configured or unavailable")));
                    }
                    try {
                        JailedDocumentStore.JailedDocReadResult result = jailedDocumentStore.readDoc(path);
                        yield ToolExecutionOutcome.nonTerminal(toJson(result));
                    } catch (JailedDocumentException ex) {
                        yield ToolExecutionOutcome.error(toJson(Map.of("error", ex.getMessage())));
                    }
                }
                case "web_search" -> {
                    String query = asString(args.get("query"));
                    if (query == null || query.isBlank()) {
                        yield ToolExecutionOutcome.error(toJson(Map.of("error", "query is required")));
                    }
                    if (!webSearchClient.isAvailable()) {
                        yield ToolExecutionOutcome.error(toJson(Map.of("error", "web_search is disabled or not configured")));
                    }
                    try {
                        WebSearchClient.WebSearchResponse result = webSearchClient.search(query);
                        yield ToolExecutionOutcome.nonTerminal(toJson(Map.of(
                                "query", result.query(),
                                "result_count", result.results().size(),
                                "truncated", result.truncated(),
                                "results", result.formattedOutput())));
                    } catch (WebSearchException | IllegalArgumentException ex) {
                        yield ToolExecutionOutcome.error(toJson(Map.of("error", ex.getMessage())));
                    }
                }
                default -> ToolExecutionOutcome.error("{\"error\":\"Unknown tool: " + call.name() + "\"}");
            };
        } catch (TgCadenceToolException ex) {
            return ToolExecutionOutcome.error(toJson(Map.of("error", ex.getMessage())));
        }
    }

    private ToolExecutionOutcome executeExclusiveControlCall(
            DialogTurnContext context,
            LlmToolCall call,
            ResolvedPolicy policy,
            TurnTarget target,
            int unreadCount,
            List<WebhookBurstMessage> burstMessages,
            DialogClient dialogClient)
            throws InterruptedException {
        Map<String, Object> args = call.arguments() == null ? Map.of() : call.arguments();
        try {
            return switch (call.name()) {
                case "save_shadow_draft" -> {
                    List<String> bubbles = extractBubbles(args.get("bubbles"));
                    if (bubbles.isEmpty()) {
                        yield ToolExecutionOutcome.error("{\"error\":\"bubbles must contain at least one non-blank string\"}");
                    }
                    if (context.isCancelled() || !context.markCommitted()) {
                        yield ToolExecutionOutcome.preemptedOutcome();
                    }
                    String notes = asString(args.get("notes"));
                    Long triggerMsgId = burstMessages.isEmpty() ? null : burstMessages.getLast().msgId();
                    ShadowDraft draft = new ShadowDraft(
                            "draft-" + UUID.randomUUID().toString().substring(0, 12),
                            target.chatId(),
                            toJson(bubbles),
                            notes,
                            "pending",
                            triggerMsgId,
                            clock.instant(),
                            null);
                    shadowDraftRepository.insert(draft);
                    shadowDraftNotifier.notifyCreated(draft, policy, target.displayName());
                    yield ToolExecutionOutcome.terminal(
                            "save_shadow_draft", toJson(Map.of("draft_id", draft.draftId(), "status", "pending")));
                }
                case "escalate_to_owner" -> {
                    String reason = asString(args.get("reason"));
                    String summary = asString(args.get("summary"));
                    if (reason == null || reason.isBlank()) {
                        reason = target.pendingEscalation() != null
                                ? target.pendingEscalation().reason()
                                : "unspecified";
                    }
                    if (context.isCancelled() || !context.markCommitted()) {
                        yield ToolExecutionOutcome.preemptedOutcome();
                    }
                    HermesWebhookEvent.MediaThumbnail thumbnail = target.pendingEscalation() != null
                            ? target.pendingEscalation().thumbnail()
                            : null;
                    EscalationRequest req = new EscalationRequest(
                            target.chatId(),
                            target.displayName(),
                            policy,
                            unreadCount,
                            reason,
                            summary == null ? "" : summary,
                            asString(args.get("suggested_reply")),
                            extractBubbles(args.get("soft_stall_bubbles")),
                            target.typingPatience(),
                            thumbnail,
                            target.recentlyInChat());
                    startPhaseEscalating(target.chatId());
                    escalationHandler.handle(req, dialogClient);
                    yield ToolExecutionOutcome.terminal(
                            "escalate_to_owner", toJson(Map.of("status", "escalated", "reason", reason)));
                }
                case "noop" -> {
                    String reason = Objects.requireNonNullElse(asString(args.get("reason")), "");
                    yield ToolExecutionOutcome.noop(
                            toJson(Map.of("status", "noop", "reason", reason)),
                            reason);
                }
                default -> ToolExecutionOutcome.error("{\"error\":\"Unknown tool: " + call.name() + "\"}");
            };
        } catch (TgCadenceToolException ex) {
            if (ex.isSilentAbort()) {
                // ADR 0004 §4, ADR 0005 §2: treat [human_takeover_active] as a clean silent abort and zero focus.
                focusPacingEngine.resetOnTakeover(target.chatId());
                log.info("Cleanly aborting turn for chat_id={} due to [{}]", target.chatId(), ex.reason().code());
                return ToolExecutionOutcome.takeoverAbort("aborted_human_takeover", toJson(Map.of("aborted", ex.reason().code())));
            }
            if (ex.reason() != WritePolicyReason.UNKNOWN) {
                String action = "aborted_" + ex.reason().code();
                log.info("Stopping turn for chat_id={} due to write policy reason={}", target.chatId(), ex.reason().code());
                return ToolExecutionOutcome.takeoverAbort(action, toJson(Map.of("aborted", ex.reason().code())));
            }
            return ToolExecutionOutcome.error(toJson(Map.of("error", ex.getMessage())));
        }
    }

    private WriteValidationResult validateWriteCall(LlmToolCall call, CacheSession session) {
        return validateWriteCall(call, session == null ? Set.of() : session.groundedStickerIds(), jsonMapper);
    }

    /**
     * Validates and canonicalizes a single outbound write tool call for hybrid prefix pre-validation
     * and strict-prefix deduplication (ADR 0016 §2, §5.4).
     */
    public static WriteValidationResult validateWriteCall(
            LlmToolCall call, Set<String> groundedStickerIds, JsonMapper mapper) {
        Map<String, Object> args = call.arguments() == null ? Map.of() : call.arguments();
        Set<String> effectiveStickers = groundedStickerIds == null ? Set.of() : groundedStickerIds;
        return switch (call.name()) {
            case "send_message" -> {
                // ADR 0011 §4: validate structured bubbles: [{text, reply_to_msg_id?}].
                List<OutboundBubble> bubbles;
                try {
                    bubbles = parseSendMessageBubbles(args.get("bubbles"));
                } catch (IllegalArgumentException ex) {
                    yield WriteValidationResult.error(ex.getMessage());
                }
                Boolean markRead = asBoolean(args.get("mark_read"));
                String canonicalKey = canonicalSendMessageKey(bubbles, markRead, mapper);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.SendMessage(canonicalKey, bubbles, markRead));
            }
            case "send_reaction" -> {
                Long msgId = asLong(args.get("msg_id"));
                if (msgId == null) {
                    yield WriteValidationResult.error("msg_id is required");
                }
                String emoji = asString(args.get("emoji"));
                Boolean markRead = asBoolean(args.get("mark_read"));
                String canonicalKey = canonicalSendReactionKey(msgId, emoji, markRead, mapper);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.SendReaction(canonicalKey, msgId, emoji, markRead));
            }
            case "send_sticker" -> {
                String rawStickerId = asString(args.get("sticker_id"));
                if (rawStickerId == null || rawStickerId.isBlank()) {
                    yield WriteValidationResult.invalidSticker("sticker_id is required");
                }
                String stickerId = rawStickerId.strip();
                // ADR 0013 §3: Fail-closed anti-hallucination guard — never invoke /mcp/dialog send_sticker
                // for a sticker_id absent from the chat's active grounded Sticker library.
                if (!effectiveStickers.contains(stickerId)) {
                    yield WriteValidationResult.invalidSticker(
                            "sticker_id is not in this chat's active grounded Sticker library");
                }
                Object rawReplyTo = args.get("reply_to_msg_id");
                Long replyToMsgId = asLong(rawReplyTo);
                if (rawReplyTo != null
                        && (replyToMsgId == null
                                || replyToMsgId <= 0L
                                || (rawReplyTo instanceof Double d && (!Double.isFinite(d) || Math.rint(d) != d))
                                || (rawReplyTo instanceof Float f && (!Float.isFinite(f) || Math.rint(f) != f)))) {
                    yield WriteValidationResult.error("reply_to_msg_id must be a positive integer message ID");
                }
                Boolean markRead = args.get("mark_read") == null
                        ? Boolean.TRUE
                        : asBoolean(args.get("mark_read"));
                String canonicalKey = canonicalSendStickerKey(stickerId, replyToMsgId, markRead, mapper);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.SendSticker(canonicalKey, stickerId, replyToMsgId, markRead));
            }
            case "edit_message" -> {
                Long msgId = asLong(args.get("msg_id"));
                String text = asString(args.get("text"));
                if (msgId == null || text == null || text.isBlank()) {
                    yield WriteValidationResult.error("msg_id and text are required");
                }
                String canonicalKey = canonicalEditMessageKey(msgId, text, mapper);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.EditMessage(canonicalKey, msgId, text));
            }
            case "delete_message" -> {
                Long msgId = asLong(args.get("msg_id"));
                if (msgId == null) {
                    yield WriteValidationResult.error("msg_id is required");
                }
                String canonicalKey = canonicalDeleteMessageKey(msgId, mapper);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.DeleteMessage(canonicalKey, msgId));
            }
            case "mark_as_read" -> {
                Long upTo = asLong(args.get("up_to_msg_id"));
                if (upTo == null) {
                    yield WriteValidationResult.error("up_to_msg_id is required");
                }
                String canonicalKey = canonicalMarkAsReadKey(upTo, mapper);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.MarkAsRead(canonicalKey, upTo));
            }
            default -> WriteValidationResult.error("Unknown write tool: " + call.name());
        };
    }

    private BatchPacingPlan planBatchPacing(
            List<ValidatedWriteSpec> validSpecs,
            CacheSession session,
            ResolvedPolicy policy,
            TurnTarget target,
            Double turnClassifiedPatience) {
        boolean hasSendMessage = false;
        int stickerCount = 0;
        int ackCount = 0;
        Set<String> stickerIds = new LinkedHashSet<>();

        for (ValidatedWriteSpec spec : validSpecs) {
            switch (spec) {
                case ValidatedWriteSpec.SendMessage ignored -> hasSendMessage = true;
                case ValidatedWriteSpec.SendSticker st -> {
                    stickerCount++;
                    stickerIds.add(st.stickerId());
                }
                case ValidatedWriteSpec.SendReaction ignored -> ackCount++;
                case ValidatedWriteSpec.MarkAsRead ignored -> ackCount++;
                case ValidatedWriteSpec.EditMessage ignored -> {}
                case ValidatedWriteSpec.DeleteMessage ignored -> {}
            }
        }

        boolean hasFocusUpdates = hasSendMessage || stickerCount > 0 || ackCount > 0;
        if (!hasSendMessage) {
            double fallbackPatience = turnClassifiedPatience != null
                    ? turnClassifiedPatience
                    : turnPacingClassifier.resolvePatience(TurnPacingClassifier.Level.NORMAL, target.typingPatience());
            return new BatchPacingPlan(
                    false,
                    0.0,
                    stickerCount,
                    ackCount,
                    hasFocusUpdates,
                    fallbackPatience,
                    null,
                    null,
                    null);
        }

        // ADR 0016 §3: Classify once per write batch over outbound text bubbles plus lightweight
        // markers for batched stickers and reactions.
        Map<String, String> stickerSummaries = findVisualSummariesSafely(stickerIds);
        List<String> classifierInputs = new ArrayList<>();
        for (ValidatedWriteSpec spec : validSpecs) {
            switch (spec) {
                case ValidatedWriteSpec.SendMessage sm -> {
                    for (OutboundBubble bubble : sm.bubbles()) {
                        classifierInputs.add(bubble.text());
                    }
                }
                case ValidatedWriteSpec.SendSticker st -> {
                    String summary = stickerSummaries.get(st.stickerId());
                    String label = (summary != null && !summary.isBlank()) ? summary : st.stickerId();
                    classifierInputs.add("[sticker: " + label + "]");
                }
                case ValidatedWriteSpec.SendReaction sr -> {
                    String label = (sr.emoji() == null || sr.emoji().isBlank()) ? "clear" : sr.emoji().strip();
                    classifierInputs.add("[reaction: " + label + "]");
                }
                case ValidatedWriteSpec.MarkAsRead ignored -> {}
                case ValidatedWriteSpec.EditMessage ignored -> {}
                case ValidatedWriteSpec.DeleteMessage ignored -> {}
            }
        }

        TurnPacingClassifier.PacingDecision pacing = turnPacingClassifier.classify(
                target.chatId(), recentContextLines(session), classifierInputs);
        double dwellBoost = turnPacingClassifier.resolveDwellBoost(pacing.dwell());
        double effectivePatience = turnPacingClassifier.resolvePatience(pacing.patience(), target.typingPatience());
        String pacingDwell = pacing.dwell().name().toLowerCase(Locale.ROOT);
        return new BatchPacingPlan(
                true,
                dwellBoost,
                stickerCount,
                ackCount,
                true,
                effectivePatience,
                effectivePatience,
                pacingDwell,
                pacing.llmClassified());
    }

    private OutboundJobQueuedResponse executeValidatedWrite(
            ValidatedWriteSpec spec,
            long chatId,
            boolean isFirstWriteOfTurn,
            Double effectivePatience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double typingCreditSec,
            DialogClient dialogClient) {
        return switch (spec) {
            case ValidatedWriteSpec.SendMessage sm -> {
                Boolean markRead = isFirstWriteOfTurn ? sm.requestedMarkRead() : Boolean.FALSE;
                OutboundJobQueuedResponse queued = dialogClient.sendMessage(
                        sm.bubbles(),
                        markRead,
                        effectivePatience,
                        holdInChatSec,
                        offlineDelaySec,
                        typingCreditSec);
                resolveActiveOneShotDirectives(chatId, queued);
                yield queued;
            }
            case ValidatedWriteSpec.SendReaction sr -> {
                Boolean markRead = isFirstWriteOfTurn ? sr.requestedMarkRead() : Boolean.FALSE;
                yield dialogClient.sendReaction(
                        sr.msgId(),
                        sr.emoji(),
                        markRead,
                        effectivePatience,
                        holdInChatSec,
                        offlineDelaySec);
            }
            case ValidatedWriteSpec.SendSticker st -> {
                Boolean markRead = isFirstWriteOfTurn
                        ? (st.requestedMarkRead() == null ? Boolean.TRUE : st.requestedMarkRead())
                        : Boolean.FALSE;
                yield dialogClient.sendSticker(
                        st.stickerId(),
                        st.replyToMsgId(),
                        markRead,
                        effectivePatience,
                        holdInChatSec,
                        offlineDelaySec);
            }
            case ValidatedWriteSpec.EditMessage em -> dialogClient.editMessage(em.msgId(), em.text());
            case ValidatedWriteSpec.DeleteMessage dm -> dialogClient.deleteMessage(dm.msgId());
            case ValidatedWriteSpec.MarkAsRead mr ->
                    dialogClient.markAsRead(mr.upToMsgId(), holdInChatSec, offlineDelaySec);
        };
    }

    private Map<String, String> findVisualSummariesSafely(Collection<String> stickerIds) {
        if (pragmaticsService == null || stickerIds == null || stickerIds.isEmpty()) {
            return Map.of();
        }
        try {
            return pragmaticsService.findVisualSummaries(stickerIds);
        } catch (RuntimeException ex) {
            log.debug("Failed to look up sticker visual summaries for pacing classifier: {}", ex.getMessage());
            return Map.of();
        }
    }

    /**
     * Computes ephemeral Block 4 {@code time_since_last_message} seconds (ADR 0016 §5.3).
     * Emits only when {@code (turnStart - lastTimestampSec) >= 300s} AND either no new messages
     * arrived on this wake or Block 3 ends on a synthetic/tool-result turn lacking a printed timestamp.
     */
    static Long resolveBlock4TimeSinceLastMessageSec(
            CacheSession session,
            Instant turnStart,
            List<WebhookBurstMessage> burstMessages,
            List<MessageRecord> activePeerMessages) {
        if (session == null || session.lastTimestampSec() == null || turnStart == null) {
            return null;
        }
        long elapsedSec = turnStart.getEpochSecond() - session.lastTimestampSec();
        if (elapsedSec < PromptAssembler.GAP_ANNOTATION_THRESHOLD_SEC) {
            return null;
        }
        boolean noNewMessages = (burstMessages == null || burstMessages.isEmpty())
                && (activePeerMessages == null || activePeerMessages.isEmpty());
        List<LlmMessage> history = session.appendOnlyHistory();
        boolean endsOnSyntheticTurn = !history.isEmpty()
                && history.getLast().role() == LlmMessage.Role.TOOL_RESULT;
        return (noNewMessages || endsOnSyntheticTurn) ? elapsedSec : null;
    }

    public static boolean isWriteTool(String toolName) {
        return toolName != null && ToolpackShaper.DIALOG_WRITE_TOOLS.contains(toolName);
    }

    public static boolean isExclusiveControlTerminal(String toolName) {
        return toolName != null && EXCLUSIVE_CONTROL_TERMINALS.contains(toolName);
    }

    public static String findMixedExclusiveTerminal(List<LlmToolCall> calls, int startIdx) {
        for (int i = startIdx; i < calls.size(); i++) {
            String name = calls.get(i).name();
            if ("escalate_to_owner".equals(name) || "save_shadow_draft".equals(name)) {
                return name;
            }
        }
        return null;
    }

    private static String resolveCommittedTerminalAction(List<CommittedWrite> committedWritesInTurn) {
        if (committedWritesInTurn.size() >= 2) {
            return "write_batch";
        }
        return committedWritesInTurn.getFirst().toolName();
    }

    private static boolean supportsHoldParams(ValidatedWriteSpec spec) {
        return switch (spec) {
            case ValidatedWriteSpec.SendMessage ignored -> true;
            case ValidatedWriteSpec.SendReaction ignored -> true;
            case ValidatedWriteSpec.SendSticker ignored -> true;
            case ValidatedWriteSpec.MarkAsRead ignored -> true;
            case ValidatedWriteSpec.EditMessage ignored -> false;
            case ValidatedWriteSpec.DeleteMessage ignored -> false;
        };
    }

    private static boolean supportsPatienceParam(ValidatedWriteSpec spec) {
        return switch (spec) {
            case ValidatedWriteSpec.SendMessage ignored -> true;
            case ValidatedWriteSpec.SendReaction ignored -> true;
            case ValidatedWriteSpec.SendSticker ignored -> true;
            case ValidatedWriteSpec.MarkAsRead ignored -> false;
            case ValidatedWriteSpec.EditMessage ignored -> false;
            case ValidatedWriteSpec.DeleteMessage ignored -> false;
        };
    }

    private void fillTrailingNoopResults(
            List<LlmToolCall> calls, int writeEndIdx, LlmContentPart.ToolResultPart[] resultSlots) {
        fillTrailingNoopResults(calls, writeEndIdx, resultSlots, jsonMapper);
    }

    public static void fillTrailingNoopResults(
            List<LlmToolCall> calls, int writeEndIdx, LlmContentPart.ToolResultPart[] resultSlots, JsonMapper mapper) {
        for (int i = writeEndIdx; i < calls.size(); i++) {
            LlmToolCall noopCall = calls.get(i);
            resultSlots[i] = new LlmContentPart.ToolResultPart(
                    noopCall.id(),
                    noopCall.name(),
                    toJsonStatic(mapper, orderedMap("status", "ignored", "reason", "trailing_noop_after_writes")),
                    false);
        }
    }

    private void fillSkippedErrors(
            List<LlmToolCall> calls,
            int fromIdx,
            int toIdxExclusive,
            boolean earlierCallsAlreadyQueued,
            LlmContentPart.ToolResultPart[] resultSlots) {
        fillSkippedErrors(calls, fromIdx, toIdxExclusive, earlierCallsAlreadyQueued, resultSlots, jsonMapper);
    }

    public static void fillSkippedErrors(
            List<LlmToolCall> calls,
            int fromIdx,
            int toIdxExclusive,
            boolean earlierCallsAlreadyQueued,
            LlmContentPart.ToolResultPart[] resultSlots,
            JsonMapper mapper) {
        for (int i = fromIdx; i < toIdxExclusive; i++) {
            LlmToolCall skippedCall = calls.get(i);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("error", "Skipped because an earlier write call in this batch failed");
            payload.put("skipped", true);
            if (earlierCallsAlreadyQueued) {
                payload.put("earlier_calls_already_queued", true);
            }
            resultSlots[i] = new LlmContentPart.ToolResultPart(
                    skippedCall.id(), skippedCall.name(), toJsonStatic(mapper, payload), true);
        }
    }

    private String buildEarlierQueuedError(String message, int alreadyQueuedCount) {
        return buildEarlierQueuedError(message, alreadyQueuedCount, jsonMapper);
    }

    public static String buildEarlierQueuedError(String message, int alreadyQueuedCount, JsonMapper mapper) {
        return toJsonStatic(mapper, orderedMap(
                "error", Objects.requireNonNullElse(message, "Validation failed"),
                "earlier_calls_already_queued", true,
                "already_queued_count", alreadyQueuedCount,
                "instruction", "Earlier write calls in this turn were already queued on Telegram. "
                        + "Do NOT repeat already-queued writes; emit only the corrected follow-up write(s), "
                        + "escalate_to_owner, or noop."));
    }

    private String buildExclusiveMixingError(String exclusiveTool, boolean earlierCallsAlreadyQueued) {
        return buildExclusiveMixingError(exclusiveTool, earlierCallsAlreadyQueued, jsonMapper);
    }

    public static String buildExclusiveMixingError(
            String exclusiveTool, boolean earlierCallsAlreadyQueued, JsonMapper mapper) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", "Exclusive control tool '" + exclusiveTool
                + "' cannot be mixed with write or other terminal tools in the same response. "
                + "Either emit only write tools, or call '" + exclusiveTool + "' alone.");
        if (earlierCallsAlreadyQueued) {
            payload.put("earlier_calls_already_queued", true);
        }
        return toJsonStatic(mapper, payload);
    }

    private static String canonicalSendMessageKey(
            List<OutboundBubble> bubbles, Boolean requestedMarkRead, JsonMapper mapper) {
        List<Map<String, Object>> normalizedBubbles = new ArrayList<>(bubbles.size());
        for (OutboundBubble bubble : bubbles) {
            Map<String, Object> entry = new TreeMap<>();
            if (bubble.replyToMsgId() != null) {
                entry.put("reply_to_msg_id", bubble.replyToMsgId());
            }
            entry.put("text", bubble.text().strip());
            normalizedBubbles.add(entry);
        }
        Map<String, Object> root = new TreeMap<>();
        root.put("bubbles", normalizedBubbles);
        root.put("mark_read", requestedMarkRead == null ? Boolean.TRUE : requestedMarkRead);
        return toJsonStatic(mapper, root);
    }

    private static String canonicalSendReactionKey(
            long msgId, String emoji, Boolean requestedMarkRead, JsonMapper mapper) {
        Map<String, Object> root = new TreeMap<>();
        root.put("emoji", emoji == null ? null : emoji.strip());
        root.put("mark_read", requestedMarkRead == null ? Boolean.TRUE : requestedMarkRead);
        root.put("msg_id", msgId);
        return toJsonStatic(mapper, root);
    }

    private static String canonicalSendStickerKey(
            String stickerId, Long replyToMsgId, Boolean requestedMarkRead, JsonMapper mapper) {
        Map<String, Object> root = new TreeMap<>();
        root.put("mark_read", requestedMarkRead == null ? Boolean.TRUE : requestedMarkRead);
        if (replyToMsgId != null) {
            root.put("reply_to_msg_id", replyToMsgId);
        }
        root.put("sticker_id", stickerId.strip());
        return toJsonStatic(mapper, root);
    }

    private static String canonicalEditMessageKey(long msgId, String text, JsonMapper mapper) {
        Map<String, Object> root = new TreeMap<>();
        root.put("msg_id", msgId);
        root.put("text", text.strip());
        return toJsonStatic(mapper, root);
    }

    private static String canonicalDeleteMessageKey(long msgId, JsonMapper mapper) {
        Map<String, Object> root = new TreeMap<>();
        root.put("msg_id", msgId);
        return toJsonStatic(mapper, root);
    }

    private static String canonicalMarkAsReadKey(long upToMsgId, JsonMapper mapper) {
        Map<String, Object> root = new TreeMap<>();
        root.put("up_to_msg_id", upToMsgId);
        return toJsonStatic(mapper, root);
    }

    public static Map<String, Object> orderedMap(Object... keysAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keysAndValues.length; i += 2) {
            map.put(String.valueOf(keysAndValues[i]), keysAndValues[i + 1]);
        }
        return map;
    }

    private record CommittedWrite(String toolName, String canonicalArgsKey, String jobId) {}

    public record WriteValidationResult(ValidatedWriteSpec spec, String errorMessage, boolean invalidStickerId) {
        static WriteValidationResult valid(ValidatedWriteSpec spec) {
            return new WriteValidationResult(spec, null, false);
        }

        static WriteValidationResult error(String errorMessage) {
            return new WriteValidationResult(null, errorMessage, false);
        }

        static WriteValidationResult invalidSticker(String errorMessage) {
            return new WriteValidationResult(null, errorMessage, true);
        }
    }

    private record BatchPacingPlan(
            boolean hasSendMessage,
            double dwellBoost,
            int stickerCount,
            int ackCount,
            boolean hasFocusUpdates,
            Double effectivePatience,
            Double classifiedPatience,
            String pacingDwell,
            Boolean pacingLlmClassified) {}

    public sealed interface ValidatedWriteSpec {
        String toolName();

        String canonicalArgsKey();

        record SendMessage(String canonicalArgsKey, List<OutboundBubble> bubbles, Boolean requestedMarkRead)
                implements ValidatedWriteSpec {
            @Override
            public String toolName() {
                return "send_message";
            }
        }

        record SendReaction(String canonicalArgsKey, long msgId, String emoji, Boolean requestedMarkRead)
                implements ValidatedWriteSpec {
            @Override
            public String toolName() {
                return "send_reaction";
            }
        }

        record SendSticker(String canonicalArgsKey, String stickerId, Long replyToMsgId, Boolean requestedMarkRead)
                implements ValidatedWriteSpec {
            @Override
            public String toolName() {
                return "send_sticker";
            }
        }

        record EditMessage(String canonicalArgsKey, long msgId, String text) implements ValidatedWriteSpec {
            @Override
            public String toolName() {
                return "edit_message";
            }
        }

        record DeleteMessage(String canonicalArgsKey, long msgId) implements ValidatedWriteSpec {
            @Override
            public String toolName() {
                return "delete_message";
            }
        }

        record MarkAsRead(String canonicalArgsKey, long upToMsgId) implements ValidatedWriteSpec {
            @Override
            public String toolName() {
                return "mark_as_read";
            }
        }
    }

    private ToolExecutionOutcome handleRecordDirectiveOutcome(
            Map<String, Object> args, CacheSession session, TurnTarget target) {
        String rawStatus = asString(args.get("status"));
        if (rawStatus == null || rawStatus.isBlank()) {
            return ToolExecutionOutcome.error(toJson(Map.of("error", "status is required")));
        }
        String status = rawStatus.strip().toLowerCase(Locale.ROOT);
        if (!VALID_DIRECTIVE_STATUSES.contains(status)) {
            return ToolExecutionOutcome.error(toJson(Map.of(
                    "error", "status must be one of: confirmed, declined, tentative, needs_owner_input")));
        }

        String summary = asString(args.get("summary"));
        if (summary == null || summary.isBlank()) {
            return ToolExecutionOutcome.error(toJson(Map.of("error", "summary is required")));
        }

        List<Directive> activeDirectives = directiveRepository.findActiveByChatId(target.chatId());
        if (activeDirectives.isEmpty()) {
            return ToolExecutionOutcome.error(toJson(Map.of(
                    "error", "No active directive exists for chat_id=" + target.chatId())));
        }

        String requestedId = asString(args.get("directive_id"));
        Directive targetDirective;
        if (requestedId == null || requestedId.isBlank()) {
            if (activeDirectives.size() > 1) {
                return ToolExecutionOutcome.error(toJson(Map.of(
                        "error", "directive_id is required when multiple active directives exist")));
            }
            targetDirective = activeDirectives.getFirst();
        } else {
            String trimmedId = requestedId.strip();
            targetDirective = activeDirectives.stream()
                    .filter(d -> d.directiveId().equals(trimmedId))
                    .findFirst()
                    .orElse(null);
            if (targetDirective == null) {
                return ToolExecutionOutcome.error(toJson(Map.of(
                        "error", "Active directive not found: " + trimmedId)));
            }
        }

        Long evidenceMsgId = asLong(args.get("evidence_msg_id"));
        String evidenceQuote = asString(args.get("evidence_quote"));
        String cleanQuote = (evidenceQuote == null || evidenceQuote.isBlank()) ? null : evidenceQuote.strip();

        // ADR 0004 §5 anti-completion-bias validation: peer-answered outcomes require post-directive peer evidence.
        if (!"needs_owner_input".equals(status)) {
            if (evidenceMsgId == null) {
                return ToolExecutionOutcome.error(toJson(Map.of(
                        "error", "evidence_msg_id is required for status '" + status + "'")));
            }
            CacheSession.MessageSnapshot snap = session.seenSnapshots().get(evidenceMsgId);
            if (snap == null) {
                return ToolExecutionOutcome.error(toJson(Map.of(
                        "error", "evidence_msg_id " + evidenceMsgId + " does not exist in observed chat messages")));
            }
            if (!"peer".equals(snap.origin())) {
                return ToolExecutionOutcome.error(toJson(Map.of(
                        "error", "evidence_msg_id " + evidenceMsgId + " must reference a peer message (origin=" + snap.origin() + ")")));
            }
            if (snap.timestampSec() < targetDirective.createdAt().getEpochSecond()) {
                return ToolExecutionOutcome.error(toJson(Map.of(
                        "error", "evidence_msg_id " + evidenceMsgId + " predates directive creation; cannot resolve prematurely without a post-directive peer reply")));
            }
        }

        DirectiveOutcomeRecorder.Result recorded = directiveOutcomeRecorder.recordOutcome(
                targetDirective.directiveId(), status, summary.strip(), evidenceMsgId, cleanQuote);
        return ToolExecutionOutcome.nonTerminal(toJson(recorded));
    }

    private void resolveActiveOneShotDirectives(long chatId, OutboundJobQueuedResponse queued) {
        // ADR 0004 §5: deterministically resolve fire-and-forget one_shot directives only after send_message succeeds.
        List<Directive> activeDirectives = directiveRepository.findActiveByChatId(chatId);
        String summary = "One-shot message queued (job_id=" + queued.jobId() + ")";
        for (Directive directive : activeDirectives) {
            if (directive.oneShot()) {
                directiveOutcomeRecorder.recordOutcome(
                        directive.directiveId(), "confirmed", summary, null, null);
            }
        }
    }

    private record TurnTarget(
            long chatId,
            String displayName,
            String username,
            String externalPeerId,
            double typingPatience,
            boolean recentlyInChat,
            InboundMediaPipeline.PendingSoftStallEscalation pendingEscalation) {}

    private record DialogEndpoint(String url, String token, String mode) {}

    private record CachedDialogEndpoint(String url, String token, String mode, Instant expiresAt) {}

    private String toJson(Object value) {
        return toJsonStatic(jsonMapper, value);
    }

    private static String toJsonStatic(JsonMapper mapper, Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            return "{}";
        }
    }

    /**
     * Parses and validates structured {@code send_message.bubbles} payloads
     * ({@code [{text, reply_to_msg_id?}]}, ADR 0011 §4).
     */
    public static List<OutboundBubble> parseSendMessageBubbles(Object raw) {
        if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
            throw new IllegalArgumentException(
                    "bubbles must be a non-empty array of {text, reply_to_msg_id?} objects");
        }
        List<OutboundBubble> result = new ArrayList<>(col.size());
        for (Object item : col) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException(
                        "each bubble in bubbles must be an object with non-blank text");
            }
            Object rawText = map.get("text");
            if (!(rawText instanceof String text) || text.isBlank()) {
                throw new IllegalArgumentException(
                        "each bubble in bubbles must include a non-blank text string");
            }
            Object rawReplyTo = map.get("reply_to_msg_id");
            Long replyTo = asLong(rawReplyTo);
            if (rawReplyTo != null
                    && (replyTo == null
                            || replyTo <= 0L
                            || (rawReplyTo instanceof Double d && (!Double.isFinite(d) || Math.rint(d) != d))
                            || (rawReplyTo instanceof Float f && (!Float.isFinite(f) || Math.rint(f) != f)))) {
                throw new IllegalArgumentException(
                        "reply_to_msg_id must be a positive integer message ID");
            }
            result.add(new OutboundBubble(text, replyTo));
        }
        return List.copyOf(result);
    }

    private static List<String> extractBubbles(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof String s) {
            return s.isBlank() ? List.of() : List.of(s);
        }
        if (raw instanceof Collection<?> col) {
            List<String> result = new ArrayList<>();
            for (Object item : col) {
                if (item != null) {
                    String str = item.toString();
                    if (!str.isBlank()) {
                        result.add(str);
                    }
                }
            }
            return List.copyOf(result);
        }
        return List.of();
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private static Integer asInteger(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(value.toString().trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static Long asLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        String text = value.toString().trim();
        if (text.startsWith("#")) {
            text = text.substring(1).trim();
        }
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Boolean asBoolean(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(value.toString().trim());
    }

    private void startPhaseReadingChat(long chatId) {
        if (activityTracker != null) {
            activityTracker.startReadingChat(chatId);
        }
    }

    private void startPhaseProcessingMedia(long chatId) {
        if (activityTracker != null) {
            activityTracker.startProcessingMedia(chatId);
        }
    }

    private void startPhaseCallingLlm(long chatId, int round) {
        if (activityTracker != null) {
            activityTracker.startCallingLlm(chatId, round);
        }
    }

    private void startPhaseExecutingTool(long chatId, String toolName) {
        if (activityTracker != null) {
            activityTracker.startExecutingTool(chatId, toolName);
        }
    }

    private void startPhaseEscalating(long chatId) {
        if (activityTracker != null) {
            activityTracker.startEscalating(chatId);
        }
    }

    private void recordTurnNoop(long chatId, String reason, Instant at) {
        if (activityTracker != null) {
            activityTracker.recordNoop(chatId, reason, at);
        }
    }

    private boolean hasPendingBurst(long chatId) {
        return pendingBurstChecker.test(chatId);
    }

    private void recordTurnError(long chatId, String code, String message, Instant at) {
        if (activityTracker != null) {
            activityTracker.recordError(chatId, code, message, at);
        }
    }

    private void recordTurnInterruption(long chatId, String code, String message, Instant at) {
        if (activityTracker != null) {
            activityTracker.recordInterruption(chatId, code, message, at);
        }
    }

    private void clearUnresolvedAlerts(long chatId) {
        if (activityTracker != null) {
            activityTracker.clearUnresolvedAlerts(chatId);
        }
    }

    private void recordContextCancellation(
            DialogTurnContext context, Instant at, String fallbackMessage) {
        if (activityTracker == null) {
            return;
        }
        DialogTurnContext.CancelReason reason = context.cancelReason();
        if (reason == null && hasPendingBurst(context.chatId())) {
            reason = DialogTurnContext.CancelReason.PEER_PREEMPTED;
        }
        String code;
        String message;
        if (reason == null) {
            code = "turn_cancelled";
            message = (fallbackMessage == null || fallbackMessage.isBlank())
                    ? "Turn cancelled"
                    : fallbackMessage;
        } else {
            code = switch (reason) {
                case PEER_PREEMPTED -> "peer_preempted";
                case OPERATOR_CANCELLED -> "operator_cancelled";
                case HUMAN_TAKEOVER -> "human_takeover";
                case SHUTDOWN -> "shutdown";
            };
            message = switch (reason) {
                case PEER_PREEMPTED -> "Preempted by newer peer message";
                case OPERATOR_CANCELLED -> "Cancelled by operator";
                case HUMAN_TAKEOVER -> "Cancelled by owner takeover";
                case SHUTDOWN -> "Interrupted by coordinator shutdown";
            };
        }
        // ADR 0010 §2: Route typed cancellations to recordInterruption rather than recordError.
        activityTracker.recordInterruption(context.chatId(), code, message, at);
    }

    private static boolean hasInterruptedCause(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof InterruptedException
                    || t instanceof java.nio.channels.ClosedByInterruptException) {
                return true;
            }
        }
        return false;
    }

    private record ToolExecutionOutcome(
            boolean terminal,
            boolean abortedByTakeover,
            boolean abortedByPreemption,
            boolean isError,
            String terminalAction,
            String resultJson,
            String noopReason) {

        static ToolExecutionOutcome nonTerminal(String json) {
            return new ToolExecutionOutcome(false, false, false, false, null, json, null);
        }

        static ToolExecutionOutcome terminal(String action, String json) {
            return new ToolExecutionOutcome(true, false, false, false, action, json, null);
        }

        static ToolExecutionOutcome noop(String json, String noopReason) {
            return new ToolExecutionOutcome(true, false, false, false, "noop", json, noopReason);
        }

        static ToolExecutionOutcome takeoverAbort(String action, String json) {
            return new ToolExecutionOutcome(true, true, false, true, action, json, null);
        }

        static ToolExecutionOutcome preemptedOutcome() {
            return new ToolExecutionOutcome(true, false, true, false, "preempted", "{}", null);
        }

        static ToolExecutionOutcome error(String json) {
            return new ToolExecutionOutcome(false, false, false, true, null, json, null);
        }
    }
}
