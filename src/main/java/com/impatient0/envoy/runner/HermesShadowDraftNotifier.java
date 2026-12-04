package com.impatient0.envoy.runner;

import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.HermesWebhookEvent;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Emits signed Hermes {@code shadow_draft} webhooks whenever {@link DialogTurnRunner} persists a
 * {@link ShadowDraft} (ADR 0002 §3, ADR 0004 §1).
 */
public final class HermesShadowDraftNotifier implements ShadowDraftNotifier {

    private static final Logger log = LoggerFactory.getLogger(HermesShadowDraftNotifier.class);
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final HermesWebhookClient hermesWebhookClient;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public HermesShadowDraftNotifier(
            HermesWebhookClient hermesWebhookClient,
            JsonMapper jsonMapper,
            Clock clock) {
        this.hermesWebhookClient =
                Objects.requireNonNull(hermesWebhookClient, "hermesWebhookClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public void notifyCreated(ShadowDraft draft, ResolvedPolicy policy, String displayName) {
        Objects.requireNonNull(draft, "draft must not be null");
        Objects.requireNonNull(policy, "policy must not be null");

        List<String> bubbles = parseBubbles(draft);
        Instant timestamp = draft.createdAt() != null ? draft.createdAt() : clock.instant();
        HermesWebhookEvent.ShadowDraftEvent event = HermesWebhookEvent.ShadowDraftEvent.of(
                timestamp,
                draft.draftId(),
                draft.chatId(),
                displayName,
                policy.primaryTag(),
                bubbles,
                draft.notes(),
                draft.triggerMsgId());
        hermesWebhookClient.emit(event);
    }

    private List<String> parseBubbles(ShadowDraft draft) {
        String raw = draft.bubblesJson();
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = jsonMapper.readValue(raw, STRING_LIST_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (JacksonException ex) {
            log.warn("Failed to parse bubbles JSON for draft_id={}", draft.draftId(), ex);
            return List.of();
        }
    }
}
