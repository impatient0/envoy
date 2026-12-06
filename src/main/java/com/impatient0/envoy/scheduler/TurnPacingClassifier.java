package com.impatient0.envoy.scheduler;

import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.PromptBlock;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.ReasoningEffort;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Post-{@code send_message} lightweight pacing classifier SPI (ADR 0005 §4).
 * Shares {@code defaults.semantic_classifier} configuration with {@link LlmUrgencyClassifier},
 * keeps timing mechanics strictly out of the main persona LLM, enforces a fail-open timeout
 * (default 2s), and falls back cleanly to a zero-latency deterministic heuristic baseline when
 * disabled, on timeout/error, or inside offline simulation.
 */
public class TurnPacingClassifier {

    private static final Logger log = LoggerFactory.getLogger(TurnPacingClassifier.class);

    private static final String SYSTEM_PROMPT = """
            Classify the conversational pacing after the outgoing Telegram DM reply below.
            Return ONLY a compact JSON object with two keys:
            {"dwell": "low|normal|high", "patience": "low|normal|high"}
            - dwell: likelihood of an immediate back-and-forth reply (high = direct question or active coordination; normal = standard exchange; low = sign-off, brief ack, or conversation wrap-up).
            - patience: deference if the peer starts typing while sending (high = casual multi-part thought easy to yield; normal = default; low = time-sensitive or short standalone answer).""";

    private static final Set<String> CLOSING_TOKENS = Set.of(
            "ok", "okay", "k", "kk", "got it", "sure", "thanks", "thx", "ty", "bye", "gn",
            "good night", "goodnight", "ttyl", "see ya", "see you", "later", "sounds good",
            "ок", "окей", "ладно", "понял", "поняла", "спасибо", "спс", "давай", "пока",
            "спокойной ночи", "угу", "ага", "до связи", "хорошо");

    private static final int MAX_RECENT_TURNS = 6;
    private static final JsonMapper DETERMINISTIC_JSON_MAPPER = JsonMapper.builder().build();

    private final LlmRouter llmRouter;
    private final PolicyCatalogProvider catalogProvider;
    private final JsonMapper jsonMapper;
    private final EnvoyMetrics metrics;

    public TurnPacingClassifier(
            LlmRouter llmRouter, PolicyCatalogProvider catalogProvider, JsonMapper jsonMapper) {
        this(llmRouter, catalogProvider, jsonMapper, EnvoyMetrics.noop());
    }

    public TurnPacingClassifier(
            LlmRouter llmRouter,
            PolicyCatalogProvider catalogProvider,
            JsonMapper jsonMapper,
            EnvoyMetrics metrics) {
        this.llmRouter = llmRouter;
        this.catalogProvider = Objects.requireNonNull(catalogProvider, "catalogProvider must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.metrics = metrics == null ? EnvoyMetrics.noop() : metrics;
    }

    public TurnPacingClassifier(LlmRouter llmRouter, PolicyCatalog catalog, JsonMapper jsonMapper) {
        this(
                llmRouter,
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                jsonMapper,
                EnvoyMetrics.noop());
    }

    public TurnPacingClassifier(
            LlmRouter llmRouter, PolicyCatalog catalog, JsonMapper jsonMapper, EnvoyMetrics metrics) {
        this(
                llmRouter,
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                jsonMapper,
                metrics);
    }

    /**
     * Creates a deterministic-only classifier (no LLM calls) for offline simulation or unit tests.
     */
    public static TurnPacingClassifier deterministicOnly(PolicyCatalogProvider catalogProvider) {
        return new TurnPacingClassifier(null, catalogProvider, DETERMINISTIC_JSON_MAPPER, EnvoyMetrics.noop());
    }

    public boolean isAvailable() {
        return llmRouter != null && isAvailable(catalogProvider.current().defaults().semanticClassifier());
    }

    private static boolean isAvailable(PolicyCatalog.Defaults.SemanticClassifier config) {
        return config.pacingEnabled()
                && config.model() != null
                && !config.model().isBlank();
    }

    public PacingDecision classify(
            long chatId, List<TurnContextLine> recentTurns, List<String> outgoingBubbles) {
        PacingDecision baseline = deterministicBaseline(outgoingBubbles);
        PolicyCatalog.Defaults.SemanticClassifier config =
                catalogProvider.current().defaults().semanticClassifier();
        if (llmRouter == null || !isAvailable(config) || outgoingBubbles == null || outgoingBubbles.isEmpty()) {
            String reason = llmRouter == null
                    ? "deterministic_only"
                    : (!isAvailable(config) ? "disabled" : "empty_bubbles");
            return recordAndLog(chatId, baseline, reason, llmRouter != null);
        }

        String userPrompt = formatPrompt(recentTurns, outgoingBubbles);
        LlmRequest request = new LlmRequest(
                chatId,
                "pacing-" + chatId,
                config.model(),
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock(SYSTEM_PROMPT, false)),
                List.of(LlmMessage.userText(userPrompt)),
                config.maxTokens());

        AtomicReference<Thread> workerRef = new AtomicReference<>();
        CompletableFuture<LlmResponse> future = CompletableFuture.supplyAsync(
                () -> {
                    workerRef.set(Thread.currentThread());
                    try {
                        return llmRouter.complete(request);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Pacing classifier interrupted", ex);
                    }
                },
                runnable -> Thread.ofVirtual().name("envoy-pacing-llm-" + chatId).start(runnable));

        try {
            LlmResponse response = future.get(config.pacingTimeout().toMillis(), TimeUnit.MILLISECONDS);
            PacingDecision parsed = parseJsonDecision(response == null ? null : response.textContent());
            if (parsed != null) {
                return recordAndLog(chatId, parsed, null, true);
            }
            return recordAndLog(chatId, baseline, "malformed_json", true);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            cancelWorker(future, workerRef);
            return recordAndLog(chatId, baseline, "interrupted", true);
        } catch (TimeoutException ex) {
            cancelWorker(future, workerRef);
            return recordAndLog(chatId, baseline, "timeout", true);
        } catch (Exception ex) {
            cancelWorker(future, workerRef);
            return recordAndLog(chatId, baseline, "error:" + ex.getClass().getSimpleName(), true);
        }
    }

    private PacingDecision recordAndLog(
            long chatId, PacingDecision decision, String fallbackReason, boolean infoLevel) {
        metrics.recordPacingClassification(decision);
        String dwell = levelName(decision.dwell());
        String patience = levelName(decision.patience());
        if (infoLevel) {
            if (fallbackReason != null) {
                log.info(
                        "Pacing classified chat_id={} dwell={} patience={} llm_classified={} fallback_reason={}",
                        chatId,
                        dwell,
                        patience,
                        decision.llmClassified(),
                        fallbackReason);
            } else {
                log.info(
                        "Pacing classified chat_id={} dwell={} patience={} llm_classified={}",
                        chatId,
                        dwell,
                        patience,
                        decision.llmClassified());
            }
        } else {
            log.debug(
                    "Pacing classified chat_id={} dwell={} patience={} llm_classified={} fallback_reason={}",
                    chatId,
                    dwell,
                    patience,
                    decision.llmClassified(),
                    fallbackReason);
        }
        return decision;
    }

    private static String levelName(Level level) {
        return level == null ? "normal" : level.name().toLowerCase(Locale.ROOT);
    }

    /**
     * Maps a discrete {@code dwell} level to a post-send {@code focus} boost via hot-reloadable YAML weights.
     */
    public double resolveDwellBoost(Level dwell) {
        PolicyCatalog.Defaults.SemanticClassifier.LabelWeights weights =
                catalogProvider.current().defaults().semanticClassifier().dwellBoosts();
        Level effective = dwell == null ? Level.NORMAL : dwell;
        return switch (effective) {
            case LOW -> weights.low();
            case NORMAL -> weights.normal();
            case HIGH -> weights.high();
        };
    }

    /**
     * Maps a discrete {@code patience} level to {@code tg-cadence}'s motor {@code patience} in {@code [0.0, 1.0]}.
     * {@link Level#NORMAL} preserves the contact's configured {@code typing_patience}; {@link Level#LOW} and
     * {@link Level#HIGH} apply the hot-reloadable YAML overrides (ADR 0005 §4).
     */
    public double resolvePatience(Level patience, double contactTypingPatience) {
        double fallback = Double.isFinite(contactTypingPatience)
                ? Math.max(0.0, Math.min(1.0, contactTypingPatience))
                : catalogProvider.current().defaults().semanticClassifier().patienceValues().normal();
        if (patience == null || patience == Level.NORMAL) {
            return fallback;
        }
        PolicyCatalog.Defaults.SemanticClassifier.LabelWeights weights =
                catalogProvider.current().defaults().semanticClassifier().patienceValues();
        return switch (patience) {
            case LOW -> weights.low();
            case HIGH -> weights.high();
            case NORMAL -> fallback;
        };
    }

    /**
     * Zero-latency deterministic fallback heuristic (ADR 0005 §4):
     * questions raise {@code dwell} to {@link Level#HIGH}, brief sign-offs/acks lower {@code dwell} to
     * {@link Level#LOW}, and {@code patience} stays {@link Level#NORMAL}.
     */
    public static PacingDecision deterministicBaseline(List<String> outgoingBubbles) {
        if (outgoingBubbles == null || outgoingBubbles.isEmpty()) {
            return new PacingDecision(Level.NORMAL, Level.NORMAL, false);
        }
        String lastNonBlank = null;
        int nonBlankCount = 0;
        for (String b : outgoingBubbles) {
            if (b != null && !b.isBlank()) {
                lastNonBlank = b.strip();
                nonBlankCount++;
            }
        }
        if (lastNonBlank == null) {
            return new PacingDecision(Level.NORMAL, Level.NORMAL, false);
        }
        if (lastNonBlank.endsWith("?") || lastNonBlank.endsWith("？")) {
            return new PacingDecision(Level.HIGH, Level.NORMAL, false);
        }
        if (nonBlankCount == 1 && lastNonBlank.length() <= 20) {
            String normalized = lastNonBlank
                    .toLowerCase(Locale.ROOT)
                    .replaceAll("[.!~,…]+$", "")
                    .strip();
            if (CLOSING_TOKENS.contains(normalized)) {
                return new PacingDecision(Level.LOW, Level.NORMAL, false);
            }
        }
        return new PacingDecision(Level.NORMAL, Level.NORMAL, false);
    }

    PacingDecision parseJsonDecision(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = stripCodeFence(raw.strip());
        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        String jsonSlice = cleaned.substring(start, end + 1);
        try {
            JsonNode node = jsonMapper.readTree(jsonSlice);
            Level dwell = parseLevel(node.path("dwell").asString(null));
            Level patience = parseLevel(node.path("patience").asString(null));
            if (dwell == null || patience == null) {
                return null;
            }
            return new PacingDecision(dwell, patience, true);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String stripCodeFence(String text) {
        if (!text.startsWith("```")) {
            return text;
        }
        int firstNewline = text.indexOf('\n');
        if (firstNewline < 0) {
            return text;
        }
        String inner = text.substring(firstNewline + 1);
        int closing = inner.lastIndexOf("```");
        return closing >= 0 ? inner.substring(0, closing).strip() : inner.strip();
    }

    private static Level parseLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "low" -> Level.LOW;
            case "normal" -> Level.NORMAL;
            case "high" -> Level.HIGH;
            default -> null;
        };
    }

    private static String formatPrompt(List<TurnContextLine> recentTurns, List<String> outgoingBubbles) {
        StringBuilder sb = new StringBuilder();
        if (recentTurns != null && !recentTurns.isEmpty()) {
            sb.append("<recent_turns>\n");
            int start = Math.max(0, recentTurns.size() - MAX_RECENT_TURNS);
            for (int i = start; i < recentTurns.size(); i++) {
                TurnContextLine line = recentTurns.get(i);
                if (line != null && line.text() != null && !line.text().isBlank()) {
                    sb.append(line.role() == null ? "turn" : line.role())
                            .append(": ")
                            .append(line.text().strip())
                            .append('\n');
                }
            }
            sb.append("</recent_turns>\n");
        }
        sb.append("<outgoing_bubbles>\n");
        for (String bubble : outgoingBubbles) {
            if (bubble != null && !bubble.isBlank()) {
                sb.append("- ").append(bubble.strip()).append('\n');
            }
        }
        sb.append("</outgoing_bubbles>");
        return sb.toString();
    }

    private static void cancelWorker(CompletableFuture<?> future, AtomicReference<Thread> workerRef) {
        future.cancel(true);
        Thread worker = workerRef.get();
        if (worker != null) {
            worker.interrupt();
        }
    }

    public enum Level {
        LOW,
        NORMAL,
        HIGH
    }

    public record PacingDecision(Level dwell, Level patience, boolean llmClassified) {}

    public record TurnContextLine(String role, String text) {}
}
