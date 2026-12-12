package com.impatient0.envoy.admin.livemonitor;

import com.impatient0.envoy.admin.livemonitor.dto.ContactMessagesPage;
import com.impatient0.envoy.admin.livemonitor.dto.LiveChatMessage;
import com.impatient0.envoy.admin.livemonitor.dto.MediaEnrichment;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Stealth conversation history proxy service backing
 * {@code GET /admin/api/contacts/{chatId}/messages}, enriching connector {@code /mcp/ro read_chat}
 * pages with Envoy-local {@link MediaArtifactRepository} transcripts/summaries (ADR 0009 §2, §3).
 */
public class LiveContactMessagesService {

    public static final int DEFAULT_MESSAGES_LIMIT = 30;
    public static final int MAX_MESSAGES_LIMIT = 100;

    private final ContactSettingsService contactSettingsService;
    private final MediaArtifactRepository mediaArtifactRepository;
    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final ConnectorActivityCache connectorActivityCache;
    private final Clock clock;

    public LiveContactMessagesService(
            ContactSettingsService contactSettingsService,
            MediaArtifactRepository mediaArtifactRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            ConnectorActivityCache connectorActivityCache,
            Clock clock) {
        this.contactSettingsService = Objects.requireNonNull(
                contactSettingsService, "contactSettingsService must not be null");
        this.mediaArtifactRepository = Objects.requireNonNull(
                mediaArtifactRepository, "mediaArtifactRepository must not be null");
        this.tgCadenceReadOnly = Objects.requireNonNull(
                tgCadenceReadOnly, "tgCadenceReadOnly must not be null");
        this.connectorActivityCache = Objects.requireNonNull(
                connectorActivityCache, "connectorActivityCache must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Fetches stealth conversation history from {@code tg-cadence} {@code /mcp/ro read_chat} and
     * enriches returned messages on the fly from {@link MediaArtifactRepository} (ADR 0009 §2, §3).
     */
    public ContactMessagesPage getContactMessages(
            long chatId, Integer limit, Long beforeMsgId, Long afterMsgId) {
        LiveContactSupport.requirePositiveChatId(chatId);
        int effectiveLimit = limit == null ? DEFAULT_MESSAGES_LIMIT : limit;
        if (effectiveLimit < 1 || effectiveLimit > MAX_MESSAGES_LIMIT) {
            throw new IllegalArgumentException(
                    "limit must be between 1 and " + MAX_MESSAGES_LIMIT);
        }
        if (beforeMsgId != null && beforeMsgId <= 0) {
            throw new IllegalArgumentException("before_msg_id must be a positive integer");
        }
        if (afterMsgId != null && afterMsgId <= 0) {
            throw new IllegalArgumentException("after_msg_id must be a positive integer");
        }

        Instant callStartedAt = clock.instant();
        ReadChatResponse response = tgCadenceReadOnly.readChat(
                chatId, effectiveLimit, beforeMsgId, null, afterMsgId);
        if (response == null) {
            throw new IllegalStateException("tg-cadence /mcp/ro read_chat returned null response");
        }
        LiveContactSupport.reconcileReadChatMetadata(
                contactSettingsService, connectorActivityCache, chatId, response, callStartedAt, true);

        List<MessageRecord> rawMessages = response.messages();
        List<Long> msgIds = rawMessages.stream()
                .filter(Objects::nonNull)
                .map(MessageRecord::msgId)
                .filter(id -> id > 0)
                .toList();

        Map<Long, MediaArtifact> artifactsByMsgId = new LinkedHashMap<>();
        if (!msgIds.isEmpty()) {
            for (MediaArtifact artifact : mediaArtifactRepository.findByChatIdAndMsgIds(chatId, msgIds)) {
                if (artifact != null) {
                    artifactsByMsgId.put(artifact.msgId(), artifact);
                }
            }
        }

        List<LiveChatMessage> enriched = new ArrayList<>(rawMessages.size());
        for (MessageRecord msg : rawMessages) {
            if (msg == null) {
                continue;
            }
            MediaArtifact artifact = artifactsByMsgId.get(msg.msgId());
            enriched.add(toLiveChatMessage(msg, artifact));
        }

        return new ContactMessagesPage(
                response.chatId(),
                response.displayName(),
                response.username(),
                response.unreadCount(),
                response.daemonInChat(),
                response.lastDaemonInChatAt(),
                response.humanActiveInChatRecently(),
                response.lastHumanMessageAt(),
                response.hasMore(),
                response.nextBeforeMsgId(),
                response.nextAfterMsgId(),
                response.activeOutboundJob(),
                response.lastAbortedDraft(),
                List.copyOf(enriched),
                response.humanTakeoverUntil());
    }

    private static LiveChatMessage toLiveChatMessage(MessageRecord msg, MediaArtifact artifact) {
        String origin = (msg.origin() != null && !msg.origin().isBlank())
                ? msg.origin().strip().toLowerCase(Locale.ROOT)
                : (msg.isOutgoing() ? "human" : "peer");
        MediaEnrichment enrichment = artifact == null
                ? null
                : new MediaEnrichment(
                        artifact.mediaType(),
                        artifact.mimeType(),
                        artifact.durationSec(),
                        artifact.transcript(),
                        artifact.toneNote(),
                        artifact.summaryText(),
                        artifact.extractedText());
        return new LiveChatMessage(
                msg.msgId(),
                msg.senderId(),
                msg.isOutgoing(),
                origin,
                msg.text(),
                msg.mediaType(),
                msg.mediaMeta(),
                msg.replyToMsgId(),
                msg.timestamp(),
                msg.editedAt(),
                msg.deletedAt(),
                msg.reactions(),
                msg.ingestedAt(),
                enrichment);
    }
}
