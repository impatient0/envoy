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
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Async lightweight 3-level LLM urgency classifier ({@code NORMAL | URGENT | EMERGENCY}) for cold-start
 * delayed bursts (ADR 0004 §3). Always fails open to {@link WakeUrgency#NORMAL} on timeout, error,
 * or unconfigured model. Reads classifier settings dynamically from {@link PolicyCatalogProvider}.
 */
public class LlmUrgencyClassifier {

    private static final Logger log = LoggerFactory.getLogger(LlmUrgencyClassifier.class);

    private static final String SYSTEM_PROMPT = """
            Classify the urgency of the incoming Telegram DM messages below into exactly one word:
            - EMERGENCY: genuine immediate physical safety threat, real medical crisis, locked out, or severe urgent personal/business emergency.
            - URGENT: time-sensitive coordination happening soon today (e.g., meeting change, waiting outside, quick deadline).
            - NORMAL: casual chat, non-urgent questions, general conversation, greetings, sarcastic banter, dark humor, memes/stickers, casual gaming or figurative hyperbole (e.g., "i'm dying", "kill me", "rip"), or unclear.
            Reply with ONLY one word: NORMAL, URGENT, or EMERGENCY.""";

    private final LlmRouter llmRouter;
    private final PolicyCatalogProvider catalogProvider;
    private final EnvoyMetrics metrics;

    public LlmUrgencyClassifier(LlmRouter llmRouter, PolicyCatalogProvider catalogProvider) {
        this(llmRouter, catalogProvider, EnvoyMetrics.noop());
    }

    public LlmUrgencyClassifier(
            LlmRouter llmRouter, PolicyCatalogProvider catalogProvider, EnvoyMetrics metrics) {
        this.llmRouter = Objects.requireNonNull(llmRouter, "llmRouter must not be null");
        this.catalogProvider = Objects.requireNonNull(catalogProvider, "catalogProvider must not be null");
        this.metrics = metrics == null ? EnvoyMetrics.noop() : metrics;
    }

    public LlmUrgencyClassifier(LlmRouter llmRouter, PolicyCatalog catalog) {
        this(
                llmRouter,
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                EnvoyMetrics.noop());
    }

    public LlmUrgencyClassifier(LlmRouter llmRouter, PolicyCatalog catalog, EnvoyMetrics metrics) {
        this(
                llmRouter,
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                metrics);
    }

    public boolean isAvailable() {
        return isAvailable(catalogProvider.current().defaults().semanticClassifier());
    }

    private static boolean isAvailable(PolicyCatalog.Defaults.SemanticClassifier config) {
        return config.urgencyEnabled()
                && config.model() != null
                && !config.model().isBlank();
    }

    public WakeUrgency classify(long chatId, List<WebhookBurstMessage> burstMessages) {
        PolicyCatalog.Defaults.SemanticClassifier config =
                catalogProvider.current().defaults().semanticClassifier();
        if (!isAvailable(config) || burstMessages == null || burstMessages.isEmpty()) {
            return recordAndReturn(WakeUrgency.NORMAL);
        }
        String formattedBurst = formatBurstForClassification(burstMessages);
        if (formattedBurst.isBlank()) {
            return recordAndReturn(WakeUrgency.NORMAL);
        }

        LlmRequest request = new LlmRequest(
                chatId,
                "urgency-" + chatId,
                config.model(),
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock(SYSTEM_PROMPT, false)),
                List.of(LlmMessage.userText(formattedBurst)),
                config.maxTokens());

        AtomicReference<Thread> workerRef = new AtomicReference<>();
        CompletableFuture<LlmResponse> future = CompletableFuture.supplyAsync(
                () -> {
                    workerRef.set(Thread.currentThread());
                    try {
                        return llmRouter.complete(request);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Urgency classifier interrupted", ex);
                    }
                },
                runnable -> Thread.ofVirtual().name("envoy-urgency-llm-" + chatId).start(runnable));

        try {
            LlmResponse response = future.get(config.timeout().toMillis(), TimeUnit.MILLISECONDS);
            return recordAndReturn(parseUrgency(response == null ? null : response.textContent()));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            cancelWorker(future, workerRef);
            return recordAndReturn(WakeUrgency.NORMAL);
        } catch (Exception ex) {
            cancelWorker(future, workerRef);
            log.debug("Urgency classifier failing open to NORMAL for chat_id={}: {}", chatId, ex.getMessage());
            return recordAndReturn(WakeUrgency.NORMAL);
        }
    }

    private WakeUrgency recordAndReturn(WakeUrgency urgency) {
        metrics.recordUrgencyClassification(urgency);
        return urgency;
    }

    static WakeUrgency parseUrgency(String raw) {
        if (raw == null || raw.isBlank()) {
            return WakeUrgency.NORMAL;
        }
        String upper = raw.strip().toUpperCase(Locale.ROOT);
        if (upper.startsWith("EMERGENCY") || upper.matches(".*\\bEMERGENCY\\b.*")) {
            return WakeUrgency.EMERGENCY;
        }
        if (upper.startsWith("URGENT") || upper.matches(".*\\bURGENT\\b.*")) {
            return WakeUrgency.URGENT;
        }
        return WakeUrgency.NORMAL;
    }

    private static String formatBurstForClassification(List<WebhookBurstMessage> messages) {
        StringBuilder sb = new StringBuilder("<peer_burst>\n");
        for (WebhookBurstMessage msg : messages) {
            if (msg == null) {
                continue;
            }
            if (msg.mediaType() != null && !msg.mediaType().isBlank()) {
                sb.append('[').append(msg.mediaType()).append("] ");
            }
            if (msg.text() != null && !msg.text().isBlank()) {
                sb.append(msg.text().strip());
            }
            sb.append('\n');
        }
        sb.append("</peer_burst>");
        return sb.toString();
    }

    private static void cancelWorker(CompletableFuture<?> future, AtomicReference<Thread> workerRef) {
        future.cancel(true);
        Thread worker = workerRef.get();
        if (worker != null) {
            worker.interrupt();
        }
    }
}
