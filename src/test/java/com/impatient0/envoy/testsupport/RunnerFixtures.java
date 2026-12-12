package com.impatient0.envoy.testsupport;

import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogTurnRunner;
import com.impatient0.envoy.runner.DialogTurnTrigger;
import com.impatient0.envoy.runner.EscalationRequest;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.ResolvedPragmaticsProfile;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.runner.StealthEscalationHandler;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService;
import com.impatient0.envoy.runner.StyleProfileCuratorService;
import com.impatient0.envoy.runner.TurnHandler;
import com.impatient0.envoy.state.ChatPragmaticsProfileRepository;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.HermesWebhookEvent;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only factories and convenience defaults for {@code com.impatient0.envoy.runner}
 * records and services, keeping test convenience out of {@code src/main} constructors.
 */
public final class RunnerFixtures {

    private RunnerFixtures() {}

    public static ChatActivityTracker chatActivityTracker(Clock clock) {
        return new ChatActivityTracker(
                ChatActivityTracker.DEFAULT_MAX_ENTRIES, clock, new LiveMonitorEventBus());
    }

    public static ChatActivityTracker chatActivityTracker(int maxEntries, Clock clock) {
        return new ChatActivityTracker(maxEntries, clock, new LiveMonitorEventBus());
    }

    public static LastPromptSnapshotStore lastPromptSnapshotStore() {
        return new LastPromptSnapshotStore(LastPromptSnapshotStore.DEFAULT_MAX_ENTRIES);
    }

    public static DialogActorCoordinator dialogActorCoordinator(TurnHandler turnHandler) {
        return new DialogActorCoordinator(turnHandler, DialogActorCoordinator.DEFAULT_SHUTDOWN_TIMEOUT);
    }

    public static StealthEscalationHandler stealthEscalationHandler(
            HermesWebhookClient hermesWebhookClient,
            RunnerProperties runnerProperties,
            Clock clock,
            StealthEscalationHandler.Sleeper sleeper) {
        return new StealthEscalationHandler(
                hermesWebhookClient,
                runnerProperties,
                StateWebhookFixtures.permissiveContactSettingsService(),
                chatId -> {},
                clock,
                sleeper);
    }

    public static StealthEscalationHandler stealthEscalationHandler(
            HermesWebhookClient hermesWebhookClient,
            RunnerProperties runnerProperties,
            ContactSettingsService contactSettingsService,
            LongConsumer pendingTimerCanceller,
            Clock clock) {
        return new StealthEscalationHandler(
                hermesWebhookClient,
                runnerProperties,
                contactSettingsService,
                pendingTimerCanceller,
                clock,
                Thread::sleep);
    }

    public static StyleProfileCuratorService styleProfileCuratorService(
            ChatStyleProfileRepository repository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock) {
        return styleProfileCuratorService(
                repository,
                tgCadenceReadOnly,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                StyleProfileCuratorService.DEFAULT_REQUEST_TIMEOUT,
                StyleProfileCuratorService.DEFAULT_MAX_OUTPUT_TOKENS);
    }

    public static StyleProfileCuratorService styleProfileCuratorService(
            ChatStyleProfileRepository repository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock,
            Duration requestTimeout,
            int maxOutputTokens) {
        return new StyleProfileCuratorService(
                repository,
                tgCadenceReadOnly,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                requestTimeout,
                maxOutputTokens,
                StyleProfileCuratorService.defaultContractPrompt(),
                StyleProfileCuratorService.defaultInstructionsPrompt());
    }

    public static StickerEmojiPragmaticsService stickerEmojiPragmaticsService(
            StickerVisualCacheRepository visualCacheRepository,
            ChatPragmaticsProfileRepository pragmaticsRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            DialogTurnRunner.DialogTokenMinter tokenMinter,
            TgCadenceMediaClient mediaClient,
            VideoMediaProcessor videoMediaProcessor,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock) {
        return stickerEmojiPragmaticsService(
                visualCacheRepository,
                pragmaticsRepository,
                tgCadenceReadOnly,
                tokenMinter,
                mediaClient,
                videoMediaProcessor,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                StickerEmojiPragmaticsService.DEFAULT_REQUEST_TIMEOUT,
                StickerEmojiPragmaticsService.DEFAULT_MAX_OUTPUT_TOKENS,
                StickerEmojiPragmaticsService.DEFAULT_MAX_VISION_SUMMARIES_PER_RUN,
                StickerEmojiPragmaticsService.DEFAULT_VISION_SUMMARY_TIMEOUT);
    }

    public static StickerEmojiPragmaticsService stickerEmojiPragmaticsService(
            StickerVisualCacheRepository visualCacheRepository,
            ChatPragmaticsProfileRepository pragmaticsRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            DialogTurnRunner.DialogTokenMinter tokenMinter,
            TgCadenceMediaClient mediaClient,
            VideoMediaProcessor videoMediaProcessor,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock,
            Duration requestTimeout,
            int maxOutputTokens,
            int maxVisionSummariesPerRun,
            Duration visionSummaryTimeout) {
        return new StickerEmojiPragmaticsService(
                visualCacheRepository,
                pragmaticsRepository,
                tgCadenceReadOnly,
                tokenMinter,
                mediaClient,
                videoMediaProcessor,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                requestTimeout,
                maxOutputTokens,
                maxVisionSummariesPerRun,
                visionSummaryTimeout,
                StickerEmojiPragmaticsService.DEFAULT_TOKEN_TTL_SEC,
                StickerEmojiPragmaticsService.defaultContractPrompt(),
                StickerEmojiPragmaticsService.defaultVisionSystemPrompt());
    }

    public static DialogTurnTrigger.DelayedBurstTrigger delayedBurstTrigger(
            long wakeId,
            long chatId,
            String dialogMcpUrl,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            List<WebhookBurstMessage> burstMessages,
            AbortedDraftSummary abortedDraft) {
        return new DialogTurnTrigger.DelayedBurstTrigger(
                wakeId,
                chatId,
                dialogMcpUrl,
                cachedDialogToken,
                tokenExpiresAt,
                burstMessages,
                abortedDraft,
                null,
                status -> {});
    }

    public static DialogTurnTrigger.DelayedBurstTrigger delayedBurstTrigger(
            long wakeId,
            long chatId,
            String dialogMcpUrl,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            List<WebhookBurstMessage> burstMessages,
            AbortedDraftSummary abortedDraft,
            Consumer<DialogTurnTrigger.WakeTerminalStatus> completionCallback) {
        return new DialogTurnTrigger.DelayedBurstTrigger(
                wakeId,
                chatId,
                dialogMcpUrl,
                cachedDialogToken,
                tokenExpiresAt,
                burstMessages,
                abortedDraft,
                null,
                completionCallback);
    }

    public static DialogTurnTrigger.ProactiveWakeTrigger proactiveWakeTrigger(
            long wakeId,
            long chatId,
            String reason,
            String payloadJson,
            String dialogMcpUrl,
            String cachedDialogToken,
            Instant tokenExpiresAt) {
        return new DialogTurnTrigger.ProactiveWakeTrigger(
                wakeId,
                chatId,
                reason,
                payloadJson,
                dialogMcpUrl,
                cachedDialogToken,
                tokenExpiresAt,
                status -> {});
    }

    public static EscalationRequest escalationRequest(
            long chatId,
            String displayName,
            ResolvedPolicy policy,
            int unreadCount,
            String reason,
            String summary,
            String suggestedReply,
            List<String> softStallBubbles,
            double typingPatience,
            HermesWebhookEvent.MediaThumbnail mediaThumbnail) {
        return new EscalationRequest(
                chatId,
                displayName,
                policy,
                unreadCount,
                reason,
                summary,
                suggestedReply,
                softStallBubbles,
                typingPatience,
                mediaThumbnail,
                false);
    }

    public static ResolvedPragmaticsProfile resolvedPragmaticsProfile(
            List<ResolvedPragmaticsProfile.ResolvedSticker> stickers,
            List<CuratedEmojiEntry> emojis) {
        return new ResolvedPragmaticsProfile(stickers, emojis, List.of(), false);
    }

    public static CacheSession cacheSession(
            long chatId,
            String sessionKey,
            String stickySessionId,
            CacheSession.SessionFingerprint fingerprint,
            StyleProfile frozenStyleProfile,
            String block1Text,
            String block2Text,
            Long windowStartMsgId,
            long lastReconciledMsgId,
            Long lastTimestampSec,
            Map<Long, CacheSession.MessageSnapshot> seenSnapshots,
            List<LlmMessage> initialHistory,
            Instant createdAt) {
        return new CacheSession(
                chatId,
                sessionKey,
                stickySessionId,
                fingerprint,
                frozenStyleProfile,
                Set.of(),
                block1Text,
                List.of(),
                block2Text,
                List.of(),
                List.of(),
                Map.of(),
                windowStartMsgId,
                lastReconciledMsgId,
                lastTimestampSec,
                seenSnapshots,
                initialHistory,
                createdAt);
    }
}
