package com.impatient0.envoy.mission;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.runner.DialogClientOpener;
import com.impatient0.envoy.runner.DialogTurnRunner;
import com.impatient0.envoy.runner.DirectiveOutcomeRecorder;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.state.ShadowDraftRepository;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Resolves pending shadow drafts via {@code approve_draft} and {@code discard_draft} (ADR 0004 §1, §5).
 */
public class DraftResolutionService {

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final ShadowDraftRepository shadowDraftRepository;
    private final DialogTurnRunner.DialogTokenMinter tokenMinter;
    private final DialogClientOpener dialogClientOpener;
    private final String defaultBaseUrl;
    private final int tokenTtlSec;
    private final DirectiveRepository directiveRepository;
    private final DirectiveOutcomeRecorder directiveOutcomeRecorder;
    private final LiveMonitorEventBus liveMonitorEventBus;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public DraftResolutionService(
            ShadowDraftRepository shadowDraftRepository,
            TgCadenceControlClient controlClient,
            DialogClientOpener dialogClientOpener,
            TgCadenceMcpProperties mcpProperties,
            int tokenTtlSec,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                shadowDraftRepository,
                controlClient,
                dialogClientOpener,
                mcpProperties,
                tokenTtlSec,
                null,
                null,
                jsonMapper,
                clock);
    }

    public DraftResolutionService(
            ShadowDraftRepository shadowDraftRepository,
            TgCadenceControlClient controlClient,
            DialogClientOpener dialogClientOpener,
            TgCadenceMcpProperties mcpProperties,
            int tokenTtlSec,
            DirectiveRepository directiveRepository,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                shadowDraftRepository,
                controlClient,
                dialogClientOpener,
                mcpProperties,
                tokenTtlSec,
                directiveRepository,
                directiveOutcomeRecorder,
                null,
                jsonMapper,
                clock);
    }

    public DraftResolutionService(
            ShadowDraftRepository shadowDraftRepository,
            TgCadenceControlClient controlClient,
            DialogClientOpener dialogClientOpener,
            TgCadenceMcpProperties mcpProperties,
            int tokenTtlSec,
            DirectiveRepository directiveRepository,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            LiveMonitorEventBus liveMonitorEventBus,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                shadowDraftRepository,
                Objects.requireNonNull(controlClient, "controlClient must not be null")::mintDialogToken,
                dialogClientOpener,
                Objects.requireNonNull(mcpProperties, "mcpProperties must not be null").baseUrl(),
                tokenTtlSec,
                directiveRepository,
                directiveOutcomeRecorder,
                liveMonitorEventBus,
                jsonMapper,
                clock);
    }

    public DraftResolutionService(
            ShadowDraftRepository shadowDraftRepository,
            DialogTurnRunner.DialogTokenMinter tokenMinter,
            DialogClientOpener dialogClientOpener,
            String defaultBaseUrl,
            int tokenTtlSec,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                shadowDraftRepository,
                tokenMinter,
                dialogClientOpener,
                defaultBaseUrl,
                tokenTtlSec,
                null,
                null,
                null,
                jsonMapper,
                clock);
    }

    public DraftResolutionService(
            ShadowDraftRepository shadowDraftRepository,
            DialogTurnRunner.DialogTokenMinter tokenMinter,
            DialogClientOpener dialogClientOpener,
            String defaultBaseUrl,
            int tokenTtlSec,
            DirectiveRepository directiveRepository,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                shadowDraftRepository,
                tokenMinter,
                dialogClientOpener,
                defaultBaseUrl,
                tokenTtlSec,
                directiveRepository,
                directiveOutcomeRecorder,
                null,
                jsonMapper,
                clock);
    }

    public DraftResolutionService(
            ShadowDraftRepository shadowDraftRepository,
            DialogTurnRunner.DialogTokenMinter tokenMinter,
            DialogClientOpener dialogClientOpener,
            String defaultBaseUrl,
            int tokenTtlSec,
            DirectiveRepository directiveRepository,
            DirectiveOutcomeRecorder directiveOutcomeRecorder,
            LiveMonitorEventBus liveMonitorEventBus,
            JsonMapper jsonMapper,
            Clock clock) {
        this.shadowDraftRepository = Objects.requireNonNull(shadowDraftRepository, "shadowDraftRepository must not be null");
        this.tokenMinter = Objects.requireNonNull(tokenMinter, "tokenMinter must not be null");
        this.dialogClientOpener = Objects.requireNonNull(dialogClientOpener, "dialogClientOpener must not be null");
        this.defaultBaseUrl = (defaultBaseUrl == null || defaultBaseUrl.isBlank())
                ? "http://127.0.0.1:8765"
                : defaultBaseUrl.strip();
        this.tokenTtlSec = tokenTtlSec > 0 ? tokenTtlSec : 900;
        this.directiveRepository = directiveRepository;
        this.directiveOutcomeRecorder = directiveOutcomeRecorder;
        this.liveMonitorEventBus = liveMonitorEventBus;
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public ApproveDraftResult approveDraft(String draftId, List<String> editedBubbles) {
        if (draftId == null || draftId.isBlank()) {
            throw new IllegalArgumentException("draft_id is required");
        }
        String cleanId = draftId.strip();
        ShadowDraft draft = shadowDraftRepository.findById(cleanId)
                .orElseThrow(() -> new DraftNotFoundException("Shadow draft not found: " + cleanId));
        if (!"pending".equals(draft.status())) {
            throw new DraftAlreadyResolvedException("Shadow draft " + cleanId + " is already " + draft.status());
        }

        List<String> effectiveBubbles = resolveBubbles(draft.bubblesJson(), editedBubbles);
        if (effectiveBubbles.isEmpty()) {
            throw new IllegalArgumentException("Draft has no non-blank bubbles to send");
        }

        // ADR 0006 §1: Mint a single-chat "rw" token on demand when owner explicitly approves a shadow draft.
        MintedDialogTokenResponse minted = tokenMinter.mintDialogToken(draft.chatId(), "rw", tokenTtlSec);
        String dialogUrl = (minted.dialogMcpUrl() != null && !minted.dialogMcpUrl().isBlank())
                ? minted.dialogMcpUrl()
                : joinDialogUrl(defaultBaseUrl);

        OutboundJobQueuedResponse queued;
        try (DialogClient dialogClient = dialogClientOpener.open(dialogUrl, minted.dialogMcpToken())) {
            // ADR 0011 §4: shadow drafts remain plain string lists and send with reply_to_msg_id=null.
            queued = dialogClient.sendMessage(
                    effectiveBubbles.stream().map(OutboundBubble::plain).toList(), true, null);
        }

        int updated = shadowDraftRepository.resolve(cleanId, "approved", clock.instant());
        if (updated == 0) {
            throw new DraftAlreadyResolvedException("Shadow draft " + cleanId + " was resolved concurrently");
        }
        resolveActiveOneShotDirectives(draft.chatId(), queued);
        if (liveMonitorEventBus != null) {
            liveMonitorEventBus.publishSnapshotChanged(draft.chatId());
        }
        return new ApproveDraftResult(
                cleanId,
                draft.chatId(),
                "approved",
                queued.jobId(),
                queued.status(),
                queued.queuePosition(),
                effectiveBubbles.size(),
                effectiveBubbles);
    }

    private void resolveActiveOneShotDirectives(long chatId, OutboundJobQueuedResponse queued) {
        if (directiveRepository == null || directiveOutcomeRecorder == null) {
            return;
        }
        // ADR 0004 §5: resolve fire-and-forget one_shot directives only after shadow-draft sendMessage succeeds.
        List<Directive> activeDirectives = directiveRepository.findActiveByChatId(chatId);
        String summary = "One-shot message queued (job_id=" + queued.jobId() + ")";
        for (Directive directive : activeDirectives) {
            if (directive.oneShot()) {
                directiveOutcomeRecorder.recordOutcome(
                        directive.directiveId(), "confirmed", summary, null, null);
            }
        }
    }

    public DiscardDraftResult discardDraft(String draftId) {
        if (draftId == null || draftId.isBlank()) {
            throw new IllegalArgumentException("draft_id is required");
        }
        String cleanId = draftId.strip();
        ShadowDraft draft = shadowDraftRepository.findById(cleanId)
                .orElseThrow(() -> new DraftNotFoundException("Shadow draft not found: " + cleanId));
        if (!"pending".equals(draft.status())) {
            throw new DraftAlreadyResolvedException("Shadow draft " + cleanId + " is already " + draft.status());
        }
        int updated = shadowDraftRepository.resolve(cleanId, "discarded", clock.instant());
        if (updated == 0) {
            throw new DraftAlreadyResolvedException("Shadow draft " + cleanId + " was resolved concurrently");
        }
        if (liveMonitorEventBus != null) {
            liveMonitorEventBus.publishSnapshotChanged(draft.chatId());
        }
        return new DiscardDraftResult(cleanId, draft.chatId(), "discarded");
    }

    private List<String> resolveBubbles(String bubblesJson, List<String> editedBubbles) {
        if (editedBubbles != null && !editedBubbles.isEmpty()) {
            return editedBubbles.stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
        }
        try {
            List<String> stored = jsonMapper.readValue(bubblesJson, STRING_LIST_TYPE);
            return stored == null ? List.of() : stored.stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
        } catch (JacksonException ex) {
            throw new IllegalStateException("Corrupt bubbles_json stored for shadow draft", ex);
        }
    }

    private static String joinDialogUrl(String baseUrl) {
        String trimmed = baseUrl;
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed + "/mcp/dialog";
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApproveDraftResult(
            @JsonProperty("draft_id") String draftId,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("status") String status,
            @JsonProperty("job_id") String jobId,
            @JsonProperty("job_status") String jobStatus,
            @JsonProperty("queue_position") int queuePosition,
            @JsonProperty("bubbles_count") int bubblesCount,
            @JsonProperty("bubbles") List<String> bubbles) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DiscardDraftResult(
            @JsonProperty("draft_id") String draftId,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("status") String status) {}

    /**
     * Subclass of {@link IllegalArgumentException} preserving existing {@code /mcp} exception
     * contracts while letting Admin REST map missing drafts to HTTP {@code 404} (ADR 0009 §3).
     */
    public static final class DraftNotFoundException extends IllegalArgumentException {
        public DraftNotFoundException(String message) {
            super(message);
        }
    }

    /**
     * Subclass of {@link IllegalStateException} preserving existing {@code /mcp} exception
     * contracts while letting Admin REST map already-resolved drafts to HTTP {@code 409} (ADR 0009 §3).
     */
    public static final class DraftAlreadyResolvedException extends IllegalStateException {
        public DraftAlreadyResolvedException(String message) {
            super(message);
        }
    }
}
