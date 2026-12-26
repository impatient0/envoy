package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmToolDefinition;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.policy.ResolvedPolicy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Thread-safe bounded in-memory LRU store holding the last live-assembled 4-block prompt snapshot
 * per {@code chat_id} for read-only Dashboard inspection (ADR 0003 §1, ADR 0007 §7).
 *
 * <p>{@link LastPromptSnapshot#block3()} intentionally captures the exact <em>pre-final-round</em>
 * LLM input history (including any prior rounds' tool calls/results from the same turn, excluding
 * the final round's assistant/tool_result output) and is locked as the REST DTO for
 * {@code /admin/api/contacts/{chatId}/prompt} (ADR 0007 §7, ADR 0016 §4). A separate bounded
 * non-REST post-round turn-message delta ({@link TurnPromptTrace#postRoundMessages()}) is stored
 * atomically alongside each snapshot inside the same LRU entry for internal evaluation tracing
 * (ADR 0023 §3) and is never serialized onto {@code /admin/api/**}.
 *
 * <p>Snapshots and post-round traces are never persisted to {@code data/envoy.db}, survive
 * {@link CacheSession} idle eviction, and strip raw base64 media payloads at capture time into
 * lightweight metadata placeholders so binary blobs never accumulate in heap or cross
 * {@code /admin/api/**}.
 */
public final class LastPromptSnapshotStore {

    public static final int DEFAULT_MAX_ENTRIES = 200;

    private final int maxEntries;
    private final LinkedHashMap<Long, StoredEntry> entries;

    public LastPromptSnapshotStore(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, StoredEntry> eldest) {
                return size() > LastPromptSnapshotStore.this.maxEntries;
            }
        };
    }

    /**
     * Atomically stores the pre-final-round REST snapshot together with its sanitized post-round
     * turn-message delta (held strictly off {@link LastPromptSnapshot}; ADR 0007 §7, ADR 0023 §3).
     */
    public synchronized void put(LastPromptSnapshot snapshot, List<SanitizedMessage> postRoundMessages) {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
        entries.put(snapshot.chatId(), new StoredEntry(snapshot, postRoundMessages));
    }

    public synchronized Optional<LastPromptSnapshot> findByChatId(long chatId) {
        if (chatId <= 0) {
            return Optional.empty();
        }
        StoredEntry entry = entries.get(chatId);
        return entry == null ? Optional.empty() : Optional.of(entry.snapshot());
    }

    /**
     * Atomically returns the pre-final-round snapshot paired with its non-REST post-round
     * turn-message delta for internal consumers such as closed-loop evaluation (ADR 0023 §3).
     */
    public synchronized Optional<TurnPromptTrace> findTurnTraceByChatId(long chatId) {
        if (chatId <= 0) {
            return Optional.empty();
        }
        StoredEntry entry = entries.get(chatId);
        return entry == null ? Optional.empty() : Optional.of(new TurnPromptTrace(entry.snapshot(), entry.postRoundMessages()));
    }

    public synchronized int size() {
        return entries.size();
    }

    public int maxEntries() {
        return maxEntries;
    }

    /**
     * Captures a sanitized pre-final-round LLM input snapshot with parallel turn-time origin-trace
     * metadata and ordered executed actions (ADR 0007 §7, ADR 0016 §4).
     */
    public static LastPromptSnapshot capture(
            long chatId,
            Instant assembledAt,
            String sessionKey,
            ResolvedPolicy policy,
            List<LlmToolDefinition> toolDefs,
            String block1Text,
            List<TextSpan> block1Spans,
            String block2Text,
            List<TextSpan> block2Spans,
            List<LlmMessage> block3History,
            String block4Suffix,
            List<OriginSource> originSources,
            Map<String, String> fieldOrigins,
            int toolRounds,
            String terminalAction,
            List<String> executedActions,
            LlmUsage usage,
            JsonMapper jsonMapper) {
        Objects.requireNonNull(assembledAt, "assembledAt must not be null");
        Objects.requireNonNull(policy, "policy must not be null");

        String safeBlock1 = block1Text == null ? "" : block1Text;
        String safeBlock2 = block2Text == null ? "" : block2Text;
        String safeBlock4 = block4Suffix == null ? "" : block4Suffix;
        int block1Tokens = TokenEstimator.estimateTokens(safeBlock1);
        int block2Tokens = TokenEstimator.estimateTokens(safeBlock2);
        int block4Tokens = TokenEstimator.estimateTokens(safeBlock4);

        SanitizedHistory sanitizedBlock3 = sanitizeHistory(block3History, jsonMapper);
        List<SanitizedMessage> sanitizedMessages = sanitizedBlock3.messages();
        int block3Tokens = sanitizedBlock3.estimatedTokens();
        boolean hasBinaryPlaceholders = sanitizedBlock3.hasBinaryMediaPlaceholders();

        List<String> toolNames = toolDefs == null
                ? List.of()
                : toolDefs.stream()
                        .filter(Objects::nonNull)
                        .map(LlmToolDefinition::name)
                        .toList();

        LlmUsage safeUsage = usage == null ? LlmUsage.ZERO : usage;
        UsageSummary usageSummary = new UsageSummary(
                safeUsage.inputTokens(),
                safeUsage.outputTokens(),
                safeUsage.cacheCreationInputTokens(),
                safeUsage.cacheReadInputTokens(),
                safeUsage.reasoningTokens(),
                safeUsage.costUsd());

        List<TextSpan> safeBlock1Spans = (block1Spans == null || block1Spans.isEmpty()) ? null : List.copyOf(block1Spans);
        List<TextSpan> safeBlock2Spans = (block2Spans == null || block2Spans.isEmpty()) ? null : List.copyOf(block2Spans);
        List<OriginSource> safeSources = (originSources == null || originSources.isEmpty()) ? null : List.copyOf(originSources);
        Map<String, String> safeFieldOrigins = (fieldOrigins == null || fieldOrigins.isEmpty()) ? null : Map.copyOf(fieldOrigins);

        String safeTerminalAction = (terminalAction == null || terminalAction.isBlank()) ? "noop" : terminalAction;
        List<String> safeExecutedActions = (executedActions == null || executedActions.isEmpty())
                ? List.of(safeTerminalAction)
                : List.copyOf(executedActions);

        return new LastPromptSnapshot(
                chatId,
                assembledAt,
                sessionKey,
                policy.primaryTag(),
                policy.mode().yamlValue(),
                policy.model(),
                policy.cacheTtl().yamlValue(),
                policy.reasoningEffort().yamlValue(),
                toolNames,
                Math.max(1, toolRounds),
                safeTerminalAction,
                safeExecutedActions,
                usageSummary,
                new TextBlock(safeBlock1, block1Tokens, true, safeBlock1Spans),
                new TextBlock(safeBlock2, block2Tokens, true, safeBlock2Spans),
                new HistoryBlock(
                        List.copyOf(sanitizedMessages),
                        sanitizedMessages.size(),
                        block3Tokens,
                        true,
                        hasBinaryPlaceholders),
                new TextBlock(safeBlock4, block4Tokens, false, null),
                block1Tokens + block2Tokens + block3Tokens + block4Tokens,
                safeSources,
                safeFieldOrigins);
    }

    /**
     * Sanitizes raw LLM messages into {@link SanitizedMessage} records, stripping binary base64
     * payloads into lightweight metadata placeholders (ADR 0007 §7).
     */
    public static List<SanitizedMessage> sanitizeMessages(List<LlmMessage> messages, JsonMapper jsonMapper) {
        return sanitizeHistory(messages, jsonMapper).messages();
    }

    private static SanitizedHistory sanitizeHistory(List<LlmMessage> messages, JsonMapper jsonMapper) {
        List<SanitizedMessage> sanitizedMessages = new ArrayList<>();
        int block3Tokens = 0;
        boolean hasBinaryPlaceholders = false;
        if (messages != null) {
            for (LlmMessage msg : messages) {
                if (msg == null) {
                    continue;
                }
                List<SanitizedPart> sanitizedParts = new ArrayList<>(msg.parts().size());
                block3Tokens += 4;
                for (LlmContentPart part : msg.parts()) {
                    switch (part) {
                        case LlmContentPart.TextPart tp -> {
                            sanitizedParts.add(SanitizedPart.text(tp.text()));
                            block3Tokens += TokenEstimator.estimateTokens(tp.text());
                        }
                        case LlmContentPart.ImagePart ip -> {
                            hasBinaryPlaceholders = true;
                            long approxBytes = approxDecodedBytes(ip.base64Data());
                            sanitizedParts.add(SanitizedPart.image(ip.mimeType(), approxBytes));
                            block3Tokens += 1200;
                        }
                        case LlmContentPart.AudioPart ap -> {
                            hasBinaryPlaceholders = true;
                            long approxBytes = approxDecodedBytes(ap.base64Data());
                            sanitizedParts.add(SanitizedPart.audio("audio/" + ap.format(), approxBytes));
                            block3Tokens += (int) Math.clamp(ap.base64Data().length() / 256L, 256, 8192);
                        }
                        case LlmContentPart.ToolUsePart tu -> {
                            String argsJson = serializeArgs(tu.input(), jsonMapper);
                            sanitizedParts.add(SanitizedPart.toolUse(tu.id(), tu.name(), argsJson));
                            block3Tokens += TokenEstimator.estimateTokens(tu.name())
                                    + TokenEstimator.estimateTokens(argsJson);
                        }
                        case LlmContentPart.ToolResultPart tr -> {
                            sanitizedParts.add(SanitizedPart.toolResult(
                                    tr.toolUseId(), tr.toolName(), tr.content(), tr.isError()));
                            block3Tokens += TokenEstimator.estimateTokens(tr.content());
                        }
                    }
                }
                String reasoning = (msg.reasoningContent() == null || msg.reasoningContent().isBlank())
                        ? null
                        : msg.reasoningContent();
                sanitizedMessages.add(new SanitizedMessage(
                        msg.role().name().toLowerCase(Locale.ROOT),
                        List.copyOf(sanitizedParts),
                        reasoning));
            }
        }
        return new SanitizedHistory(List.copyOf(sanitizedMessages), block3Tokens, hasBinaryPlaceholders);
    }

    static long approxDecodedBytes(String base64) {
        if (base64 == null || base64.isEmpty()) {
            return 0L;
        }
        int len = base64.length();
        int padding = 0;
        if (len >= 2 && base64.charAt(len - 1) == '=' && base64.charAt(len - 2) == '=') {
            padding = 2;
        } else if (base64.charAt(len - 1) == '=') {
            padding = 1;
        }
        return Math.max(0L, ((long) len * 3L) / 4L - padding);
    }

    private static String serializeArgs(Map<String, Object> input, JsonMapper jsonMapper) {
        if (input == null || input.isEmpty()) {
            return "{}";
        }
        if (jsonMapper != null) {
            try {
                return jsonMapper.writeValueAsString(input);
            } catch (JacksonException ignored) {
                // Fall back to Map.toString() if serialization fails.
            }
        }
        return input.toString();
    }

    private record StoredEntry(
            LastPromptSnapshot snapshot,
            List<SanitizedMessage> postRoundMessages) {

        private StoredEntry {
            Objects.requireNonNull(snapshot, "snapshot must not be null");
            postRoundMessages = postRoundMessages == null ? List.of() : List.copyOf(postRoundMessages);
        }
    }

    private record SanitizedHistory(
            List<SanitizedMessage> messages,
            int estimatedTokens,
            boolean hasBinaryMediaPlaceholders) {}

    /**
     * Internal non-REST pairing of the pre-final-round {@link LastPromptSnapshot} with the
     * sanitized final-round assistant/{@code tool_result} delta (ADR 0007 §7, ADR 0023 §3).
     */
    public record TurnPromptTrace(
            LastPromptSnapshot snapshot,
            List<SanitizedMessage> postRoundMessages) {

        public TurnPromptTrace {
            Objects.requireNonNull(snapshot, "snapshot must not be null");
            postRoundMessages = postRoundMessages == null ? List.of() : List.copyOf(postRoundMessages);
        }
    }

    /**
     * REST snapshot DTO for {@code /admin/api/contacts/{chatId}/prompt}; {@link #block3()}
     * strictly holds the pre-final-round LLM input history (ADR 0007 §7, ADR 0016 §4).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LastPromptSnapshot(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("assembled_at") Instant assembledAt,
            @JsonProperty("session_key") String sessionKey,
            @JsonProperty("policy_profile") String policyProfile,
            @JsonProperty("mode") String mode,
            @JsonProperty("model") String model,
            @JsonProperty("cache_ttl") String cacheTtl,
            @JsonProperty("reasoning_effort") String reasoningEffort,
            @JsonProperty("tool_names") List<String> toolNames,
            @JsonProperty("tool_rounds") int toolRounds,
            @JsonProperty("terminal_action") String terminalAction,
            @JsonProperty("executed_actions") List<String> executedActions,
            @JsonProperty("usage") UsageSummary usage,
            @JsonProperty("block1") TextBlock block1,
            @JsonProperty("block2") TextBlock block2,
            @JsonProperty("block3") HistoryBlock block3,
            @JsonProperty("block4") TextBlock block4,
            @JsonProperty("total_estimated_tokens") int totalEstimatedTokens,
            @JsonProperty("sources") List<OriginSource> sources,
            @JsonProperty("field_origins") Map<String, String> fieldOrigins) {

        public LastPromptSnapshot {
            String safeTerminal = (terminalAction == null || terminalAction.isBlank()) ? "noop" : terminalAction;
            toolNames = toolNames == null ? List.of() : List.copyOf(toolNames);
            // ADR 0016 §4: Preserve ordered executed_actions with legacy [terminal_action] fallback.
            executedActions = (executedActions == null || executedActions.isEmpty())
                    ? List.of(safeTerminal)
                    : List.copyOf(executedActions);
            sources = sources == null ? null : List.copyOf(sources);
            fieldOrigins = fieldOrigins == null ? null : Map.copyOf(fieldOrigins);
        }
    }

    public record OriginSource(
            @JsonProperty("source_id") String sourceId,
            @JsonProperty("label") String label,
            @JsonProperty("kind") String kind) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TextSpan(
            @JsonProperty("text") String text,
            @JsonProperty("source_id") String sourceId) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UsageSummary(
            @JsonProperty("input_tokens") int inputTokens,
            @JsonProperty("output_tokens") int outputTokens,
            @JsonProperty("cache_creation_input_tokens") int cacheCreationInputTokens,
            @JsonProperty("cache_read_input_tokens") int cacheReadInputTokens,
            @JsonProperty("reasoning_tokens") int reasoningTokens,
            @JsonProperty("cost_usd") Double costUsd) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TextBlock(
            @JsonProperty("text") String text,
            @JsonProperty("estimated_tokens") int estimatedTokens,
            @JsonProperty("cached") boolean cached,
            @JsonProperty("spans") List<TextSpan> spans) {}

    public record HistoryBlock(
            @JsonProperty("messages") List<SanitizedMessage> messages,
            @JsonProperty("message_count") int messageCount,
            @JsonProperty("estimated_tokens") int estimatedTokens,
            @JsonProperty("cached") boolean cached,
            @JsonProperty("has_binary_media_placeholders") boolean hasBinaryMediaPlaceholders) {

        public HistoryBlock {
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SanitizedMessage(
            @JsonProperty("role") String role,
            @JsonProperty("parts") List<SanitizedPart> parts,
            @JsonProperty("reasoning_content") String reasoningContent) {

        public SanitizedMessage {
            parts = parts == null ? List.of() : List.copyOf(parts);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SanitizedPart(
            @JsonProperty("type") String type,
            @JsonProperty("text") String text,
            @JsonProperty("mime_type") String mimeType,
            @JsonProperty("approx_bytes") Long approxBytes,
            @JsonProperty("tool_name") String toolName,
            @JsonProperty("tool_use_id") String toolUseId,
            @JsonProperty("arguments_json") String argumentsJson,
            @JsonProperty("is_error") Boolean isError) {

        static SanitizedPart text(String text) {
            return new SanitizedPart("text", text, null, null, null, null, null, null);
        }

        static SanitizedPart image(String mimeType, long approxBytes) {
            return new SanitizedPart("image", null, mimeType, approxBytes, null, null, null, null);
        }

        static SanitizedPart audio(String mimeType, long approxBytes) {
            return new SanitizedPart("audio", null, mimeType, approxBytes, null, null, null, null);
        }

        static SanitizedPart toolUse(String toolUseId, String toolName, String argumentsJson) {
            return new SanitizedPart("tool_use", null, null, null, toolName, toolUseId, argumentsJson, null);
        }

        static SanitizedPart toolResult(String toolUseId, String toolName, String content, boolean isError) {
            return new SanitizedPart("tool_result", content, null, null, toolName, toolUseId, null, isError);
        }
    }
}
