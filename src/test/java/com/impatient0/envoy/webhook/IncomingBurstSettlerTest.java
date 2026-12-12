package com.impatient0.envoy.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.state.ChatSettings;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class IncomingBurstSettlerTest {

    private static final Instant T0 = Instant.parse("2026-12-01T12:00:00Z");

    @Test
    void settlesSinglePeerMessageWithinConfiguredBaseWindowAndPreservesFields() {
        MutableClock clock = new MutableClock(T0);
        FakeSettleScheduler scheduler = new FakeSettleScheduler(clock);
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        WebhookProperties.BurstSettleConfig cfg = new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(4), Duration.ofSeconds(20));

        try (IncomingBurstSettler settler = new IncomingBurstSettler(
                dispatcher, () -> cfg, clock, () -> 0.5, scheduler)) {
            AbortedDraftSummary draft = new AbortedDraftSummary(
                    "job-1", "aborted_new_message", List.of("a"), List.of("b"));
            PeerMessageWebhookPayload msg = peerMessage(
                    101L, 10L, "hey", false, null, draft, true, 1_795_975_100L, "tok-1");

            assertThat(settler.submitPeerMessage(msg)).isTrue();
            assertThat(dispatcher.bursts).isEmpty();

            // 0.5 in [2s, 4s] -> 3s delay
            clock.advance(Duration.ofSeconds(2));
            scheduler.runDue();
            assertThat(dispatcher.bursts).isEmpty();

            clock.advance(Duration.ofSeconds(1));
            scheduler.runDue();
            assertThat(dispatcher.bursts).hasSize(1);

            IncomingBurstWebhookPayload settled = dispatcher.bursts.getFirst();
            assertThat(settled.event()).isEqualTo("peer_message");
            assertThat(settled.chatId()).isEqualTo(101L);
            assertThat(settled.daemonInChat()).isTrue();
            assertThat(settled.lastDaemonInChatAt()).isEqualTo(1_795_975_100L);
            assertThat(settled.abortedDraft()).isEqualTo(draft);
            assertThat(settled.burstMessages()).extracting(WebhookBurstMessage::msgId).containsExactly(10L);
        }
    }

    @Test
    void resetsBaseWindowOnSubsequentMessagesCappedAtMaxWaitAndPreservesLatestNonNullAbortedDraft() {
        MutableClock clock = new MutableClock(T0);
        FakeSettleScheduler scheduler = new FakeSettleScheduler(clock);
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        WebhookProperties.BurstSettleConfig cfg = new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(3), Duration.ofSeconds(3), Duration.ofSeconds(4), Duration.ofSeconds(5));

        try (IncomingBurstSettler settler = new IncomingBurstSettler(
                dispatcher, () -> cfg, clock, () -> 0.0, scheduler)) {
            AbortedDraftSummary draft = new AbortedDraftSummary(
                    "job-2", "aborted_new_message", List.of("yo"), List.of("wait"));
            settler.submitPeerMessage(peerMessage(
                    202L, 1L, "first", false, null, draft, false, null, "tok-a"));

            clock.advance(Duration.ofSeconds(2));
            // Resets base window (+3s -> T0+5s), and null abortedDraft must not overwrite earlier draft.
            settler.submitPeerMessage(peerMessage(
                    202L, 2L, "second", false, null, null, true, 1_795_975_200L, "tok-b"));

            clock.advance(Duration.ofSeconds(2)); // T0+4s
            settler.submitPeerMessage(peerMessage(
                    202L, 3L, "third", false, null, null, true, 1_795_975_201L, "tok-c"));

            // Base delay from T0+4s would be T0+7s, but maxWait=5s caps at T0+5s.
            clock.advance(Duration.ofSeconds(1)); // T0+5s
            scheduler.runDue();
            assertThat(dispatcher.bursts).hasSize(1);

            IncomingBurstWebhookPayload settled = dispatcher.bursts.getFirst();
            assertThat(settled.burstMessages())
                    .extracting(WebhookBurstMessage::msgId)
                    .containsExactly(1L, 2L, 3L);
            assertThat(settled.abortedDraft()).isEqualTo(draft);
            assertThat(settled.daemonInChat()).isTrue();
            assertThat(settled.lastDaemonInChatAt()).isEqualTo(1_795_975_201L);
        }
    }

    @Test
    void collapsesInBufferEditsAndDeduplicatesWithoutDuplicatingBubbles() {
        MutableClock clock = new MutableClock(T0);
        FakeSettleScheduler scheduler = new FakeSettleScheduler(clock);
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        WebhookProperties.BurstSettleConfig cfg = new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(20));

        try (IncomingBurstSettler settler = new IncomingBurstSettler(
                dispatcher, () -> cfg, clock, () -> 0.0, scheduler)) {
            // Older message arriving first as an edit, edited twice before settle.
            settler.submitPeerMessage(peerMessage(
                    303L, 5L, "old v2", true, "old v1", null, false, null, "tok-1"));
            // New message arriving in buffer, duplicated once, then edited in place.
            settler.submitPeerMessage(peerMessage(
                    303L, 10L, "helo", false, null, null, false, null, "tok-2"));
            settler.submitPeerMessage(peerMessage(
                    303L, 10L, "helo", false, null, null, false, null, "tok-3"));
            settler.submitPeerMessage(peerMessage(
                    303L, 5L, "old v3", true, "old v2", null, false, null, "tok-4"));
            settler.submitPeerMessage(peerMessage(
                    303L, 10L, "hello!", true, "helo", null, false, null, "tok-5"));
            settler.submitPeerMessage(peerMessage(
                    303L, 11L, "btw", false, null, null, false, null, "tok-6"));

            clock.advance(Duration.ofSeconds(2));
            scheduler.runDue();
            assertThat(dispatcher.bursts).hasSize(1);

            List<WebhookBurstMessage> msgs = dispatcher.bursts.getFirst().burstMessages();
            assertThat(msgs).hasSize(3);
            assertThat(msgs.get(0).msgId()).isEqualTo(5L);
            assertThat(msgs.get(0).text()).isEqualTo("old v3");
            assertThat(msgs.get(0).edited()).isTrue();
            assertThat(msgs.get(0).previousText()).isEqualTo("old v1");

            assertThat(msgs.get(1).msgId()).isEqualTo(10L);
            assertThat(msgs.get(1).text()).isEqualTo("hello!");
            assertThat(msgs.get(1).edited()).isFalse();
            assertThat(msgs.get(1).previousText()).isNull();

            assertThat(msgs.get(2).msgId()).isEqualTo(11L);
            assertThat(msgs.get(2).text()).isEqualTo("btw");
        }
    }

    @Test
    void extendsBurstOnPeerTypingCappedAtMaxWaitAndSettlesPromptlyOnTypingCancel() {
        MutableClock clock = new MutableClock(T0);
        FakeSettleScheduler scheduler = new FakeSettleScheduler(clock);
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        WebhookProperties.BurstSettleConfig cfg = new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(7));

        try (IncomingBurstSettler settler = new IncomingBurstSettler(
                dispatcher, () -> cfg, clock, () -> 0.0, scheduler)) {
            // Peer typing with no active buffer records expiry without creating or dispatching a burst.
            assertThat(settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 404L, true, 6.0)))
                    .isTrue();
            assertThat(settler.typingExpiresAt(404L)).isEqualTo(T0.plusSeconds(6));
            clock.advance(Duration.ofSeconds(10));
            scheduler.runDue();
            assertThat(dispatcher.bursts).isEmpty();

            // First message starts base settle at +2s.
            Instant burstStart = clock.instant();
            settler.submitPeerMessage(peerMessage(
                    404L, 1L, "part 1", false, null, null, false, null, "tok-1"));
            assertThat(settler.typingExpiresAt(404L)).isNull();

            // Peer starts typing at +1s -> extends settle to +5s (1s + 4s typingExtend).
            clock.advance(Duration.ofSeconds(1));
            settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 404L, true, 6.0));

            clock.advance(Duration.ofSeconds(2)); // burstStart + 3s (past base 2s)
            scheduler.runDue();
            assertThat(dispatcher.bursts).isEmpty();

            // Refresh typing at +4s -> +8s capped by maxWait=7s (burstStart + 7s).
            clock.advance(Duration.ofSeconds(1)); // burstStart + 4s
            settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 404L, true, 6.0));
            assertThat(settler.typingExpiresAt(404L)).isEqualTo(burstStart.plusSeconds(10));

            // Peer cancels typing at +4.5s (past baseTargetAt=+2s) -> clears typing and settles promptly.
            clock.advance(Duration.ofMillis(500));
            settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 404L, false, 0.0));
            assertThat(settler.typingExpiresAt(404L)).isNull();
            scheduler.runDue();
            assertThat(dispatcher.bursts).hasSize(1);
        }
    }

    @Test
    void enforcesMaxWaitCapEvenUnderContinuousTyping() {
        MutableClock clock = new MutableClock(T0);
        FakeSettleScheduler scheduler = new FakeSettleScheduler(clock);
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        WebhookProperties.BurstSettleConfig cfg = new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(6));

        try (IncomingBurstSettler settler = new IncomingBurstSettler(
                dispatcher, () -> cfg, clock, () -> 0.0, scheduler)) {
            settler.submitPeerMessage(peerMessage(
                    505L, 1L, "hello", false, null, null, false, null, "tok-1"));
            clock.advance(Duration.ofSeconds(1));
            settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 505L, true, 6.0));
            clock.advance(Duration.ofSeconds(3)); // T0+4s
            settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 505L, true, 6.0));

            clock.advance(Duration.ofSeconds(1)); // T0+5s
            scheduler.runDue();
            assertThat(dispatcher.bursts).isEmpty();

            clock.advance(Duration.ofSeconds(1)); // T0+6s == maxWait
            scheduler.runDue();
            assertThat(dispatcher.bursts).hasSize(1);
        }
    }

    @Test
    void cancelsUnsettledBufferTypingStateAndForwardsHumanTakeover() {
        MutableClock clock = new MutableClock(T0);
        FakeSettleScheduler scheduler = new FakeSettleScheduler(clock);
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        WebhookProperties.BurstSettleConfig cfg = WebhookProperties.BurstSettleConfig.defaults();

        try (IncomingBurstSettler settler = new IncomingBurstSettler(
                dispatcher, () -> cfg, clock, () -> 0.0, scheduler)) {
            settler.submitPeerMessage(peerMessage(
                    606L, 1L, "cancelled msg", false, null, null, false, null, "tok-606"));
            settler.submitPeerMessage(peerMessage(
                    707L, 1L, "other chat", false, null, null, false, null, "tok-707"));
            settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 606L, true, 6.0));

            HumanTakeoverWebhookPayload takeover = new HumanTakeoverWebhookPayload(
                    "human_takeover", 606L, "outgoing_message", T0.getEpochSecond());
            assertThat(settler.submitHumanTakeover(takeover)).isTrue();
            assertThat(settler.typingExpiresAt(606L)).isNull();
            assertThat(dispatcher.takeovers).containsExactly(takeover);

            clock.advance(Duration.ofSeconds(25));
            scheduler.runDue();
            assertThat(dispatcher.bursts).hasSize(1);
            assertThat(dispatcher.bursts.getFirst().chatId()).isEqualTo(707L);
        }
    }

    @Test
    void rejectsEventsAndCancelsTimersAfterCloseAndValidatesBurstSettleConfig() {
        MutableClock clock = new MutableClock(T0);
        FakeSettleScheduler scheduler = new FakeSettleScheduler(clock);
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        AtomicReference<WebhookProperties.BurstSettleConfig> cfgRef =
                new AtomicReference<>(WebhookProperties.BurstSettleConfig.defaults());

        IncomingBurstSettler settler = new IncomingBurstSettler(
                dispatcher, cfgRef::get, clock, () -> 0.0, scheduler);
        assertThat(settler.submitPeerMessage(peerMessage(
                808L, 1L, "before close", false, null, null, false, null, "tok-808"))).isTrue();
        settler.close();

        assertThat(settler.submitPeerMessage(peerMessage(
                808L, 2L, "after close", false, null, null, false, null, "tok-808"))).isFalse();
        assertThat(settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 808L, true, 6.0)))
                .isFalse();
        assertThat(settler.submitHumanTakeover(new HumanTakeoverWebhookPayload(
                "human_takeover", 808L, "outgoing_message", T0.getEpochSecond()))).isFalse();

        clock.advance(Duration.ofSeconds(30));
        scheduler.runDue();
        assertThat(dispatcher.bursts).isEmpty();

        assertThatThrownBy(() -> new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(-1), Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(20)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(5), Duration.ofSeconds(4), Duration.ofSeconds(4), Duration.ofSeconds(20)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(4), Duration.ofSeconds(3)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shortCircuitsPeerEventsBeforeBufferingWhenPausedIgnoredOrObserveOnlyWhileForwardingTakeover() {
        MutableClock clock = new MutableClock(T0);
        FakeSettleScheduler scheduler = new FakeSettleScheduler(clock);
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        WebhookProperties.BurstSettleConfig cfg = WebhookProperties.BurstSettleConfig.defaults();

        ContactSettingsService settingsService = inMemoryContactSettings(clock);
        settingsService.updateSettings(1001L, List.of("friend"), null, true, null, true);
        settingsService.pauseChat(1001L, "manual_pause");
        settingsService.updateSettings(1002L, List.of(), null, true, null, true); // IGNORE
        settingsService.updateSettings(1003L, List.of("observe"), null, true, null, true); // OBSERVE_ONLY
        settingsService.updateSettings(1004L, List.of("friend"), null, true, null, true); // active

        try (IncomingBurstSettler settler = new IncomingBurstSettler(
                dispatcher, () -> cfg, clock, () -> 0.0, scheduler, settingsService)) {
            // ADR 0010 §3: Pre-ingress peer_typing is recorded before shouldDropIngress short-circuits
            // paused/observe_only/ignore chats, and cleared when peer_message arrives, without buffering bursts.
            assertThat(settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 1001L, true, 6.0)))
                    .isTrue();
            assertThat(settler.activePeerTypingExpiresAt(1001L)).isEqualTo(T0.plusSeconds(6));
            assertThat(settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 1003L, true, 6.0)))
                    .isTrue();
            assertThat(settler.activePeerTypingExpiresAt(1003L)).isEqualTo(T0.plusSeconds(6));

            assertThat(settler.submitPeerMessage(peerMessage(
                    1001L, 1L, "paused", false, null, null, false, null, null))).isTrue();
            assertThat(settler.activePeerTypingExpiresAt(1001L)).isNull();
            assertThat(settler.hasPendingBurst(1001L)).isFalse();

            assertThat(settler.submitPeerMessage(peerMessage(
                    1002L, 1L, "ignored", false, null, null, false, null, null))).isTrue();
            assertThat(settler.submitPeerMessage(peerMessage(
                    1003L, 1L, "observe", false, null, null, false, null, null))).isTrue();
            assertThat(settler.activePeerTypingExpiresAt(1003L)).isNull();
            assertThat(settler.hasPendingBurst(1003L)).isFalse();

            // human_takeover MUST still forward even when chat is paused so ScheduledWakeService can reconcile unpause.
            HumanTakeoverWebhookPayload takeover = new HumanTakeoverWebhookPayload(
                    "human_takeover", 1001L, "outgoing_message", T0.getEpochSecond());
            assertThat(settler.submitHumanTakeover(takeover)).isTrue();
            assertThat(dispatcher.takeovers).containsExactly(takeover);

            // Active chat buffers and supports explicit cancelPendingBurst (used on stealth escalation).
            assertThat(settler.submitPeerMessage(peerMessage(
                    1004L, 1L, "will cancel", false, null, null, false, null, null))).isTrue();
            settler.cancelPendingBurst(1004L);

            clock.advance(Duration.ofSeconds(30));
            scheduler.runDue();
            assertThat(dispatcher.bursts).isEmpty();
        }
    }

    private static ContactSettingsService inMemoryContactSettings(Clock clock) {
        Map<Long, ChatSettings> store = new ConcurrentHashMap<>();
        ChatSettingsRepository repo = (ChatSettingsRepository) Proxy.newProxyInstance(
                ChatSettingsRepository.class.getClassLoader(),
                new Class<?>[] {ChatSettingsRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findByChatId" -> Optional.ofNullable(store.get((Long) args[0]));
                    case "findAll" -> List.copyOf(store.values());
                    case "upsert" -> {
                        ChatSettings s = (ChatSettings) args[0];
                        store.put(s.chatId(), s);
                        yield null;
                    }
                    case "upsertConfiguration" -> {
                        long cid = (Long) args[0];
                        Instant now = (Instant) args[3];
                        store.compute(cid, (k, cur) -> new ChatSettings(
                                cid,
                                (String) args[1],
                                (String) args[2],
                                cur != null && cur.autonomyPaused(),
                                cur == null ? null : cur.autonomyPausedReason(),
                                cur == null ? null : cur.pausedAt(),
                                cur == null ? now : cur.createdAt(),
                                now));
                        yield null;
                    }
                    case "pauseChat" -> {
                        long cid = (Long) args[0];
                        Instant pausedAt = (Instant) args[2];
                        Instant now = (Instant) args[3];
                        store.compute(cid, (k, cur) -> new ChatSettings(
                                cid,
                                cur == null ? "[]" : cur.tagsJson(),
                                cur == null ? null : cur.externalPeerId(),
                                true,
                                (String) args[1],
                                pausedAt,
                                cur == null ? now : cur.createdAt(),
                                now));
                        yield null;
                    }
                    case "clearPauseLatch" -> {
                        long cid = (Long) args[0];
                        Instant now = (Instant) args[1];
                        ChatSettings cur = store.get(cid);
                        if (cur != null && cur.autonomyPaused()) {
                            store.put(cid, new ChatSettings(
                                    cid, cur.tagsJson(), cur.externalPeerId(),
                                    false, null, null, cur.createdAt(), now));
                            yield 1;
                        }
                        yield 0;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")));
        return new ContactSettingsService(repo, resolver, JsonMapper.builder().build(), clock);
    }

    @Test
    void peeksPendingBurstListsPendingChatsAndFlushesImmediately() {
        MutableClock clock = new MutableClock(T0);
        FakeSettleScheduler scheduler = new FakeSettleScheduler(clock);
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        WebhookProperties.BurstSettleConfig cfg = new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(4), Duration.ofSeconds(20));

        try (IncomingBurstSettler settler = new IncomingBurstSettler(
                dispatcher, () -> cfg, clock, () -> 0.5, scheduler)) {
            assertThat(settler.peekPendingBurst(301L)).isEmpty();
            assertThat(settler.pendingChatIds()).isEmpty();
            assertThat(settler.flushNow(301L)).isFalse();

            settler.submitPeerMessage(peerMessage(
                    301L, 1L, "first", false, null, null, false, null, "tok"));
            clock.advance(Duration.ofSeconds(2));
            settler.submitPeerMessage(peerMessage(
                    301L, 2L, "second", false, null, null, false, null, "tok"));
            settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 301L, true, 6.0));

            assertThat(settler.pendingChatIds()).containsExactly(301L);
            IncomingBurstSettler.PendingBurstSnapshot snap = settler.peekPendingBurst(301L).orElseThrow();
            assertThat(snap.chatId()).isEqualTo(301L);
            assertThat(snap.messageCount()).isEqualTo(2);
            assertThat(snap.earliestAt()).isEqualTo(T0);
            assertThat(snap.latestAt()).isEqualTo(T0.plusSeconds(2));
            assertThat(snap.scheduledSettleAt()).isEqualTo(T0.plusSeconds(7));
            assertThat(snap.typingExpiresAt()).isEqualTo(T0.plusSeconds(8));
            assertThat(snap.extendedByTyping()).isFalse();

            // Flush immediately cancels settle timer and dispatches buffered burst once.
            assertThat(settler.flushNow(301L)).isTrue();
            assertThat(dispatcher.bursts).hasSize(1);
            assertThat(dispatcher.bursts.getFirst().burstMessages())
                    .extracting(WebhookBurstMessage::msgId)
                    .containsExactly(1L, 2L);
            assertThat(settler.peekPendingBurst(301L)).isEmpty();
            assertThat(settler.pendingChatIds()).isEmpty();

            // Advancing past original settle time must not double-dispatch.
            clock.advance(Duration.ofSeconds(20));
            scheduler.runDue();
            assertThat(dispatcher.bursts).hasSize(1);

            // cancelPendingBurstIfPresent reports true when burst present and false when absent.
            settler.submitPeerMessage(peerMessage(
                    302L, 1L, "cancel me", false, null, null, false, null, "tok"));
            assertThat(settler.cancelPendingBurstIfPresent(302L)).isTrue();
            assertThat(settler.cancelPendingBurstIfPresent(302L)).isFalse();
        }
    }

    @Test
    void submitPeerMessagePreemptsNonDroppedChatsWhilePeerTypingAndDroppedIngressNeverPreempt() {
        MutableClock clock = new MutableClock(T0);
        FakeSettleScheduler scheduler = new FakeSettleScheduler(clock);
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        WebhookProperties.BurstSettleConfig cfg = new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(20));

        ChatSettingsRepository settingsRepo = (ChatSettingsRepository) Proxy.newProxyInstance(
                ChatSettingsRepository.class.getClassLoader(),
                new Class<?>[] {ChatSettingsRepository.class},
                (proxy, method, args) -> {
                    if ("findByChatId".equals(method.getName())) {
                        long chatId = (long) args[0];
                        if (chatId == 501L) {
                            return Optional.of(new ChatSettings(
                                    chatId, "[\"friend\"]", null, true, "manual", T0, T0, T0));
                        }
                        if (chatId == 502L) {
                            return Optional.of(new ChatSettings(
                                    chatId, "[\"ignore\"]", null, false, null, null, T0, T0));
                        }
                        return Optional.of(new ChatSettings(
                                chatId, "[\"friend\"]", null, false, null, null, T0, T0));
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        PolicyResolver policyResolver = PolicyResolver.forStaticCatalog(
                new PolicyLoader().load(Path.of("config/policies.yaml")));
        ContactSettingsService contactSettingsService = new ContactSettingsService(
                settingsRepo, policyResolver, JsonMapper.builder().build(), clock);

        List<Long> preemptedChats = new ArrayList<>();
        AtomicReference<IncomingBurstSettler> settlerRef = new AtomicReference<>();
        List<Boolean> pendingVisibleDuringPreempt = new ArrayList<>();
        try (IncomingBurstSettler settler = new IncomingBurstSettler(
                dispatcher,
                () -> cfg,
                clock,
                () -> 0.0,
                scheduler,
                contactSettingsService,
                chatId -> {
                    pendingVisibleDuringPreempt.add(settlerRef.get().hasPendingBurst(chatId));
                    preemptedChats.add(chatId);
                })) {
            settlerRef.set(settler);

            assertThat(settler.hasPendingBurst(503L)).isFalse();
            // Paused (501) and ignore (502) chats are dropped without buffering or preempting.
            assertThat(settler.submitPeerMessage(peerMessage(
                    501L, 1L, "paused", false, null, null, false, null, "tok"))).isTrue();
            assertThat(settler.submitPeerMessage(peerMessage(
                    502L, 2L, "ignored", false, null, null, false, null, "tok"))).isTrue();
            assertThat(preemptedChats).isEmpty();
            assertThat(settler.hasPendingBurst(501L)).isFalse();
            assertThat(settler.hasPendingBurst(502L)).isFalse();

            // peer_typing on active chat (503) must never preempt.
            assertThat(settler.submitPeerTyping(new PeerTypingWebhookPayload(
                    "peer_typing", 503L, true, 6.0))).isTrue();
            assertThat(preemptedChats).isEmpty();
            assertThat(settler.hasPendingBurst(503L)).isFalse();

            // Non-dropped peer_message buffers burst, exposes hasPendingBurst=true, and fires preemptor.
            assertThat(settler.submitPeerMessage(peerMessage(
                    503L, 3L, "hi", false, null, null, false, null, "tok"))).isTrue();
            assertThat(preemptedChats).containsExactly(503L);
            assertThat(pendingVisibleDuringPreempt).containsExactly(true);
            assertThat(settler.hasPendingBurst(503L)).isTrue();

            // Follow-up peer_typing extends settle window without firing preemptor again.
            assertThat(settler.submitPeerTyping(new PeerTypingWebhookPayload(
                    "peer_typing", 503L, true, 6.0))).isTrue();
            assertThat(preemptedChats).containsExactly(503L);

            // After settling, hasPendingBurst returns false.
            clock.advance(Duration.ofSeconds(4));
            scheduler.runDue();
            assertThat(settler.hasPendingBurst(503L)).isFalse();
            assertThat(dispatcher.bursts).hasSize(1);
        }
    }

    @Test
    void addsMediaGraceOnlyForCaptionMediaTypesClampedToMaxWaitAndRecordsSettleElapsedSec() throws Exception {
        MutableClock clock = new MutableClock(T0);
        FakeSettleScheduler scheduler = new FakeSettleScheduler(clock);
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        WebhookProperties.BurstSettleConfig cfg = new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(2),
                Duration.ofSeconds(2),
                Duration.ofSeconds(4),
                Duration.ofSeconds(6),
                Duration.ofMillis(2500));

        // 4-arg constructor preserves default 2500ms mediaGrace; negative mediaGrace is rejected.
        assertThat(new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(20))
                .mediaGrace()).isEqualTo(Duration.ofMillis(2500));
        assertThatThrownBy(() -> new WebhookProperties.BurstSettleConfig(
                Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4),
                Duration.ofSeconds(20), Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);

        try (IncomingBurstSettler settler = new IncomingBurstSettler(
                dispatcher, () -> cfg, clock, () -> 0.0, scheduler)) {
            // 1. Caption media ("photo", "VIDEO", "document") adds 2500ms -> 4500ms total wait.
            settler.submitPeerMessage(peerMediaMessage(801L, 1L, "photo"));
            settler.submitPeerMessage(peerMediaMessage(802L, 1L, "VIDEO"));
            settler.submitPeerMessage(peerMediaMessage(803L, 1L, "document"));

            // Non-caption media & plain text use base 2000ms without mediaGrace.
            settler.submitPeerMessage(peerMediaMessage(804L, 1L, null));
            settler.submitPeerMessage(peerMediaMessage(805L, 1L, "sticker"));
            settler.submitPeerMessage(peerMediaMessage(806L, 1L, "voice"));
            settler.submitPeerMessage(peerMediaMessage(807L, 1L, "audio"));
            settler.submitPeerMessage(peerMediaMessage(808L, 1L, "gif"));
            settler.submitPeerMessage(peerMediaMessage(809L, 1L, "video_note"));

            clock.advance(Duration.ofSeconds(2)); // T0 + 2s
            scheduler.runDue();
            assertThat(dispatcher.bursts)
                    .extracting(IncomingBurstWebhookPayload::chatId)
                    .containsExactlyInAnyOrder(804L, 805L, 806L, 807L, 808L, 809L);
            for (IncomingBurstWebhookPayload settled : dispatcher.bursts) {
                assertThat(settled.settleElapsedSec()).isEqualTo(2.0);
            }
            dispatcher.bursts.clear();

            clock.advance(Duration.ofSeconds(2)); // T0 + 4s (before 4.5s)
            scheduler.runDue();
            assertThat(dispatcher.bursts).isEmpty();

            clock.advance(Duration.ofMillis(500)); // T0 + 4.5s
            scheduler.runDue();
            assertThat(dispatcher.bursts)
                    .extracting(IncomingBurstWebhookPayload::chatId)
                    .containsExactlyInAnyOrder(801L, 802L, 803L);
            for (IncomingBurstWebhookPayload settled : dispatcher.bursts) {
                assertThat(settled.settleElapsedSec()).isEqualTo(4.5);
            }
            dispatcher.bursts.clear();

            // 2. Plain-text follow-up after a photo in the same burst cancels remaining mediaGrace and uses normal 2s base.
            Instant burstStart = clock.instant();
            settler.submitPeerMessage(peerMediaMessage(810L, 1L, "photo"));
            clock.advance(Duration.ofSeconds(1)); // burstStart + 1s
            settler.submitPeerMessage(peerMediaMessage(810L, 2L, null)); // follow-up caption text

            clock.advance(Duration.ofMillis(1999)); // burstStart + 2.999s
            scheduler.runDue();
            assertThat(dispatcher.bursts).isEmpty();

            clock.advance(Duration.ofMillis(1)); // burstStart + 3.0s (2.0s after follow-up)
            scheduler.runDue();
            assertThat(dispatcher.bursts).hasSize(1);
            IncomingBurstWebhookPayload followUpSettled = dispatcher.bursts.getFirst();
            assertThat(followUpSettled.chatId()).isEqualTo(810L);
            assertThat(followUpSettled.burstMessages()).extracting(WebhookBurstMessage::msgId).containsExactly(1L, 2L);
            assertThat(followUpSettled.settleElapsedSec()).isEqualTo(2.0);
            dispatcher.bursts.clear();

            // 3. Caption media arriving late in a burst still clamps to maxWait = 6s from firstArrival.
            settler.submitPeerMessage(peerMediaMessage(811L, 1L, null));
            clock.advance(Duration.ofSeconds(4)); // +4s
            settler.submitPeerMessage(peerMediaMessage(811L, 2L, "photo")); // +4.5s would be +8.5s, clamped to +6s
            clock.advance(Duration.ofSeconds(2)); // +6s == maxWait (2.0s after latestArrival)
            scheduler.runDue();
            assertThat(dispatcher.bursts).hasSize(1);
            assertThat(dispatcher.bursts.getFirst().chatId()).isEqualTo(811L);
            assertThat(dispatcher.bursts.getFirst().settleElapsedSec()).isEqualTo(2.0);

            // 4. JSON compatibility: settle_elapsed_sec round-trips and defaults to null when omitted.
            JsonMapper mapper = JsonMapper.builder().build();
            String jsonWithElapsed = mapper.writeValueAsString(dispatcher.bursts.getFirst());
            assertThat(jsonWithElapsed).contains("\"settle_elapsed_sec\":2.0");
            IncomingBurstWebhookPayload roundTripped = mapper.readValue(jsonWithElapsed, IncomingBurstWebhookPayload.class);
            assertThat(roundTripped.settleElapsedSec()).isEqualTo(2.0);
            String jsonWithoutElapsed = jsonWithElapsed.replace(",\"settle_elapsed_sec\":2.0", "");
            IncomingBurstWebhookPayload legacyParsed = mapper.readValue(jsonWithoutElapsed, IncomingBurstWebhookPayload.class);
            assertThat(legacyParsed.settleElapsedSec()).isNull();
        }
    }

    private static PeerMessageWebhookPayload peerMediaMessage(long chatId, long msgId, String mediaType) {
        return new PeerMessageWebhookPayload(
                "peer_message",
                chatId,
                "Peer " + chatId,
                "peer" + chatId,
                1,
                false,
                null,
                new WebhookBurstMessage(
                        msgId,
                        mediaType == null ? "hello" : null,
                        null,
                        mediaType,
                        null,
                        "2026-12-01T12:00:00Z",
                        false,
                        null),
                null);
    }

    private static PeerMessageWebhookPayload peerMessage(
            long chatId,
            long msgId,
            String text,
            boolean edited,
            String previousText,
            AbortedDraftSummary abortedDraft,
            boolean daemonInChat,
            Long lastDaemonInChatAt,
            String ignoredToken) {
        return new PeerMessageWebhookPayload(
                "peer_message",
                chatId,
                "Peer " + chatId,
                "peer" + chatId,
                1,
                daemonInChat,
                lastDaemonInChatAt,
                new WebhookBurstMessage(
                        msgId, text, null, null, null, "2026-12-01T12:00:00Z", edited, previousText),
                abortedDraft);
    }

    private static final class RecordingDispatcher implements IncomingBurstDispatcher {
        final List<IncomingBurstWebhookPayload> bursts = new ArrayList<>();
        final List<HumanTakeoverWebhookPayload> takeovers = new ArrayList<>();

        @Override
        public boolean submitIncomingBurst(IncomingBurstWebhookPayload payload) {
            bursts.add(payload);
            return true;
        }

        @Override
        public void onHumanTakeover(HumanTakeoverWebhookPayload payload) {
            takeovers.add(payload);
        }
    }

    private static final class FakeSettleScheduler implements IncomingBurstSettler.SettleScheduler {
        private final Clock clock;
        private final List<ScheduledItem> items = new ArrayList<>();

        FakeSettleScheduler(Clock clock) {
            this.clock = clock;
        }

        @Override
        public IncomingBurstSettler.Cancellable schedule(Duration delay, Runnable task) {
            ScheduledItem item = new ScheduledItem(clock.instant().plus(delay), task);
            items.add(item);
            return () -> item.cancelled = true;
        }

        void runDue() {
            while (true) {
                Instant now = clock.instant();
                ScheduledItem next = items.stream()
                        .filter(i -> !i.cancelled && !i.executed && !i.fireAt.isAfter(now))
                        .min(Comparator.comparing(i -> i.fireAt))
                        .orElse(null);
                if (next == null) {
                    return;
                }
                next.executed = true;
                next.task.run();
            }
        }

        private static final class ScheduledItem {
            final Instant fireAt;
            final Runnable task;
            boolean cancelled;
            boolean executed;

            ScheduledItem(Instant fireAt, Runnable task) {
                this.fireAt = fireAt;
                this.task = task;
            }
        }
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            current = current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
