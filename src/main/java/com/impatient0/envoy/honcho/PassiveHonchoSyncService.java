package com.impatient0.envoy.honcho;

import com.impatient0.envoy.mcp.InboxDialogSummary;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.HonchoWatermark;
import com.impatient0.envoy.state.HonchoWatermarkRepository;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.state.MediaArtifactRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Idempotent passive Honcho synchronization loop polling {@code tg-cadence} {@code /mcp/ro}
 * and advancing {@code honcho_watermarks} in SQLite WAL per uploaded batch (ADR 0003 §4–5).
 */
public class PassiveHonchoSyncService {

    private static final Logger log = LoggerFactory.getLogger(PassiveHonchoSyncService.class);

    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final PolicyResolver policyResolver;
    private final HonchoWatermarkRepository watermarkRepository;
    private final MediaArtifactRepository mediaArtifactRepository;
    private final HonchoClient honchoClient;
    private final HonchoPeerIdResolver peerIdResolver;
    private final HonchoMessageMapper messageMapper;
    private final HonchoProperties properties;
    private final ContactSettingsService contactSettingsService;
    private final Clock clock;

    private final Object syncLock = new Object();
    private final Set<String> ensuredWorkspaces = ConcurrentHashMap.newKeySet();
    private final Set<String> ensuredGlobalPeers = ConcurrentHashMap.newKeySet();
    private final Set<String> ensuredChatSessions = ConcurrentHashMap.newKeySet();
    private volatile Long lastInboxPollTs;

    public PassiveHonchoSyncService(
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            PolicyResolver policyResolver,
            HonchoWatermarkRepository watermarkRepository,
            MediaArtifactRepository mediaArtifactRepository,
            HonchoClient honchoClient,
            HonchoPeerIdResolver peerIdResolver,
            HonchoMessageMapper messageMapper,
            HonchoProperties properties,
            Clock clock) {
        this(
                tgCadenceReadOnly,
                policyResolver,
                watermarkRepository,
                mediaArtifactRepository,
                honchoClient,
                peerIdResolver,
                messageMapper,
                properties,
                null,
                clock);
    }

    public PassiveHonchoSyncService(
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            PolicyResolver policyResolver,
            HonchoWatermarkRepository watermarkRepository,
            MediaArtifactRepository mediaArtifactRepository,
            HonchoClient honchoClient,
            HonchoPeerIdResolver peerIdResolver,
            HonchoMessageMapper messageMapper,
            HonchoProperties properties,
            ContactSettingsService contactSettingsService,
            Clock clock) {
        this.tgCadenceReadOnly = Objects.requireNonNull(tgCadenceReadOnly, "tgCadenceReadOnly must not be null");
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        this.watermarkRepository = Objects.requireNonNull(watermarkRepository, "watermarkRepository must not be null");
        this.mediaArtifactRepository = Objects.requireNonNull(mediaArtifactRepository, "mediaArtifactRepository must not be null");
        this.honchoClient = Objects.requireNonNull(honchoClient, "honchoClient must not be null");
        this.peerIdResolver = Objects.requireNonNull(peerIdResolver, "peerIdResolver must not be null");
        this.messageMapper = Objects.requireNonNull(messageMapper, "messageMapper must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.contactSettingsService = contactSettingsService;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Scheduled(
            fixedDelayString = "${envoy.honcho.sync-interval:60s}",
            initialDelayString = "${envoy.honcho.sync-initial-delay:60s}")
    public void runScheduledSync() {
        try {
            SyncResult result = syncOnce();
            if (result.messagesUploaded() > 0 || result.failedDialogs() > 0) {
                log.info(
                        "Passive Honcho sync completed: dialogs_inspected={} dialogs_synced={} messages_uploaded={} failed_dialogs={}",
                        result.dialogsInspected(),
                        result.dialogsSynced(),
                        result.messagesUploaded(),
                        result.failedDialogs());
            }
        } catch (Exception ex) {
            log.warn("Passive Honcho sync cycle failed: {}", ex.getMessage());
        }
    }

    public SyncResult syncOnce() {
        synchronized (syncLock) {
            long pollStartedSec = clock.instant().getEpochSecond();
            List<InboxDialogSummary> dialogs = fetchAllUpdatedDialogs(lastInboxPollTs);
            int dialogsInspected = dialogs.size();
            int dialogsSynced = 0;
            AtomicInteger messagesUploaded = new AtomicInteger();
            int failedDialogs = 0;

            for (InboxDialogSummary dialog : dialogs) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                if (dialog == null) {
                    continue;
                }
                // ADR 0006 §4: Reconcile offline manual replies against Envoy chat_settings pause state.
                if (contactSettingsService != null && dialog.lastHumanMessageAt() != null) {
                    contactSettingsService.reconcileHumanMessage(
                            dialog.chatId(), Instant.ofEpochSecond(dialog.lastHumanMessageAt()));
                }
                ContactSettings settings = contactSettingsService != null
                        ? contactSettingsService.getOrDefault(dialog.chatId())
                        : ContactSettings.defaultFor(dialog.chatId());
                ResolvedPolicy policy = policyResolver.resolve(
                        dialog.chatId(), settings.tags());
                if (!policy.honchoSync() || policy.mode() == PolicyMode.IGNORE) {
                    continue;
                }
                try {
                    syncDialog(dialog, settings, messagesUploaded);
                    dialogsSynced++;
                } catch (RuntimeException ex) {
                    failedDialogs++;
                    log.warn("Passive Honcho sync failed for chat_id={}: {}", dialog.chatId(), ex.getMessage());
                }
            }

            if (failedDialogs == 0 && !Thread.currentThread().isInterrupted()) {
                lastInboxPollTs = pollStartedSec;
            }
            return new SyncResult(dialogsInspected, dialogsSynced, messagesUploaded.get(), failedDialogs);
        }
    }

    private List<InboxDialogSummary> fetchAllUpdatedDialogs(Long since) {
        List<InboxDialogSummary> collected = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;

        while (true) {
            InboxStatusQuery query = new InboxStatusQuery(
                    properties.getInboxPageLimit(),
                    cursor,
                    null,
                    null,
                    since,
                    false,
                    null,
                    null);
            InboxStatusResponse response = tgCadenceReadOnly.getInboxStatus(query);
            if (response == null) {
                break;
            }
            collected.addAll(response.dialogs());
            String nextCursor = response.nextCursor();
            if (nextCursor == null || nextCursor.isBlank() || !seenCursors.add(nextCursor)) {
                break;
            }
            cursor = nextCursor;
        }
        return collected;
    }

    private void syncDialog(
            InboxDialogSummary dialog, ContactSettings settings, AtomicInteger uploadedCounter) {
        long chatId = dialog.chatId();
        String workspaceId = peerIdResolver.validateId(properties.getWorkspaceId(), "workspaceId");
        String sessionId = peerIdResolver.sessionId(chatId);
        HonchoWatermark existingWatermark = watermarkRepository.findByChatId(chatId).orElse(null);

        long currentWatermarkMsgId = existingWatermark != null ? existingWatermark.lastSyncedMsgId() : 0L;
        Instant currentWatermarkAt = existingWatermark != null ? existingWatermark.lastSyncedAt() : clock.instant();
        long afterMsgId = currentWatermarkMsgId;

        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            ReadChatResponse page = tgCadenceReadOnly.readChat(
                    chatId, properties.getReadChatPageLimit(), null, null, afterMsgId);
            if (page == null || page.messages().isEmpty()) {
                break;
            }

            if (contactSettingsService != null && page.lastHumanMessageAt() != null) {
                contactSettingsService.reconcileHumanMessage(
                        chatId, Instant.ofEpochSecond(page.lastHumanMessageAt()));
            }
            String contactPeerId = peerIdResolver.resolveContactPeerId(chatId, settings.externalPeerId());

            long filterFloor = afterMsgId;
            List<MessageRecord> incremental = page.messages().stream()
                    .filter(Objects::nonNull)
                    .filter(m -> m.msgId() > filterFloor)
                    .sorted(Comparator.comparingLong(MessageRecord::msgId))
                    .toList();

            if (incremental.isEmpty()) {
                break;
            }

            long maxSeenMsgId = currentWatermarkMsgId;
            Instant maxSeenAt = currentWatermarkAt;
            List<HonchoMessageMapper.MappedHonchoMessage> mapped = new ArrayList<>();

            for (MessageRecord msg : incremental) {
                if (msg.msgId() > maxSeenMsgId) {
                    maxSeenMsgId = msg.msgId();
                    if (msg.timestamp() > 0) {
                        maxSeenAt = Instant.ofEpochSecond(msg.timestamp());
                    }
                }
                if (msg.deletedAt() != null) {
                    continue;
                }
                MediaArtifact artifact = mediaArtifactRepository
                        .findByChatIdAndMsgId(chatId, msg.msgId())
                        .orElse(null);
                messageMapper.map(chatId, contactPeerId, msg, artifact).ifPresent(mapped::add);
            }

            if (!mapped.isEmpty()) {
                ensureChatSessionIdempotently(workspaceId, chatId, sessionId, contactPeerId);

                int batchSize = HttpHonchoClient.MAX_MESSAGES_PER_BATCH;
                for (int start = 0; start < mapped.size(); start += batchSize) {
                    int end = Math.min(start + batchSize, mapped.size());
                    List<HonchoMessageMapper.MappedHonchoMessage> chunk = mapped.subList(start, end);
                    List<HonchoApiModels.MessageInput> inputs = chunk.stream()
                            .map(HonchoMessageMapper.MappedHonchoMessage::input)
                            .toList();

                    honchoClient.addMessages(workspaceId, sessionId, inputs);
                    uploadedCounter.addAndGet(inputs.size());

                    HonchoMessageMapper.MappedHonchoMessage lastInChunk = chunk.getLast();
                    currentWatermarkMsgId = lastInChunk.msgId();
                    currentWatermarkAt = lastInChunk.messageInstant() != null
                            ? lastInChunk.messageInstant()
                            : clock.instant();
                    upsertWatermark(chatId, contactPeerId, sessionId, currentWatermarkMsgId, currentWatermarkAt);
                }
            }

            // Advance past trailing or all-deleted messages so soft-deleted rows never stall sync.
            if (maxSeenMsgId > currentWatermarkMsgId) {
                currentWatermarkMsgId = maxSeenMsgId;
                currentWatermarkAt = maxSeenAt != null ? maxSeenAt : clock.instant();
                upsertWatermark(chatId, contactPeerId, sessionId, currentWatermarkMsgId, currentWatermarkAt);
            }

            if (!page.hasMore()) {
                break;
            }
            long nextAfter = page.nextAfterMsgId() != null ? page.nextAfterMsgId() : maxSeenMsgId;
            if (nextAfter <= afterMsgId) {
                break;
            }
            afterMsgId = nextAfter;
        }
    }

    private void ensureChatSessionIdempotently(
            String workspaceId, long chatId, String sessionId, String contactPeerId) {
        if (ensuredWorkspaces.add(workspaceId)) {
            try {
                honchoClient.getOrCreateWorkspace(workspaceId, Map.of());
            } catch (RuntimeException ex) {
                ensuredWorkspaces.remove(workspaceId);
                throw ex;
            }
        }

        String ownerPeerId = peerIdResolver.validateId(properties.getOwnerPeerId(), "ownerPeerId");
        String envoyPeerId = peerIdResolver.validateId(properties.getEnvoyPeerId(), "envoyPeerId");
        ensureGlobalPeer(workspaceId, ownerPeerId, Map.of());
        ensureGlobalPeer(workspaceId, envoyPeerId, Map.of("role", "daemon_proxy"));

        String sessionKey = workspaceId + "|" + sessionId + "|" + contactPeerId;
        if (ensuredChatSessions.contains(sessionKey)) {
            return;
        }

        honchoClient.getOrCreatePeer(workspaceId, contactPeerId, Map.of("chat_id", chatId));
        // ADR 0003 §4: enroll DM session strictly into its own per-chat scope (never shared work/personal scopes).
        honchoClient.getOrCreateScope(workspaceId, sessionId);

        Map<String, HonchoApiModels.PeerConfig> threePeers = messageMapper.threePeerSessionConfig(contactPeerId);
        honchoClient.getOrCreateSession(workspaceId, sessionId, threePeers, List.of(sessionId));
        honchoClient.addSessionPeers(workspaceId, sessionId, threePeers);
        honchoClient.updateSessionPeerConfig(workspaceId, sessionId, envoyPeerId, threePeers.get(envoyPeerId));
        honchoClient.addScopeSessions(workspaceId, sessionId, List.of(sessionId));

        ensuredChatSessions.add(sessionKey);
    }

    private void ensureGlobalPeer(String workspaceId, String peerId, Map<String, Object> metadata) {
        String key = workspaceId + "|" + peerId;
        if (ensuredGlobalPeers.add(key)) {
            try {
                honchoClient.getOrCreatePeer(workspaceId, peerId, metadata);
            } catch (RuntimeException ex) {
                ensuredGlobalPeers.remove(key);
                throw ex;
            }
        }
    }

    private void upsertWatermark(
            long chatId, String contactPeerId, String sessionId, long lastSyncedMsgId, Instant lastSyncedAt) {
        Instant now = clock.instant();
        watermarkRepository.upsert(new HonchoWatermark(
                chatId,
                contactPeerId,
                sessionId,
                lastSyncedMsgId,
                lastSyncedAt,
                now));
    }

    public record SyncResult(
            int dialogsInspected,
            int dialogsSynced,
            int messagesUploaded,
            int failedDialogs) {}
}
