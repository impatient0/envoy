package com.impatient0.envoy.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class ConnectorActivityCacheTest {

    private static final Instant T0 = Instant.parse("2026-12-07T12:00:00Z");

    @Test
    void enforcesLruCap200AndTracksActiveEntries() {
        MutableClock clock = new MutableClock(T0);
        ConnectorActivityCache cache = new ConnectorActivityCache(200, clock);
        assertThat(cache.maxEntries()).isEqualTo(ConnectorActivityCache.DEFAULT_MAX_ENTRIES);

        for (long chatId = 1; chatId <= 205; chatId++) {
            cache.recordDaemonActivity(new DaemonActivityWebhookPayload(
                    "daemon_activity",
                    chatId,
                    chatId == 205,
                    chatId == 205,
                    chatId == 205 ? "typing" : "idle",
                    null,
                    null,
                    null,
                    null,
                    T0.getEpochSecond() + chatId));
        }

        assertThat(cache.size()).isEqualTo(200);
        assertThat(cache.findByChatId(1L)).isEmpty();
        assertThat(cache.findByChatId(5L)).isEmpty();
        assertThat(cache.findByChatId(6L)).isPresent();
        assertThat(cache.activeEntries()).containsOnlyKeys(205L);
    }

    @Test
    void reconcilesAuthoritativelyFromReadChatAndPreservesOnlyFresherWebhookTransitions() {
        MutableClock clock = new MutableClock(T0);
        ConnectorActivityCache cache = StateWebhookFixtures.connectorActivityCache(clock);

        // Stale daemon_typing=true from a dropped webhook teardown.
        cache.recordDaemonActivity(new DaemonActivityWebhookPayload(
                "daemon_activity", 101L, true, true, "typing", null, 1_795_975_000L, null, null, 1_795_975_000L));
        assertThat(cache.findByChatId(101L)).get().satisfies(s -> assertThat(s.daemonTyping()).isTrue());

        // Authoritative read_chat started after the stale webhook clears daemon_typing=true.
        clock.advance(Duration.ofSeconds(5));
        Instant callStartedAt = clock.instant();
        ReadChatResponse authoritativeIdle = McpFixtures.readChatResponse(
                101L, "Alice", "alice", "online", null, false, 0, false, null,
                null, null, List.of(), false, null, null, false, 1_795_975_003L, false, "idle", null);
        ConnectorActivityCache.CachedConnectorState reconciled =
                cache.reconcileFromReadChat(101L, authoritativeIdle, callStartedAt);
        assertThat(reconciled.daemonTyping()).isFalse();
        assertThat(reconciled.daemonInChat()).isFalse();
        assertThat(reconciled.motorPhase()).isEqualTo("idle");

        // Now simulate a webhook arriving while a read_chat RPC is in flight.
        Instant inflightCallStart = clock.instant();
        clock.advance(Duration.ofSeconds(1));
        cache.recordDaemonActivity(new DaemonActivityWebhookPayload(
                "daemon_activity", 101L, true, false, "viewport_hold", 30.0, 1_795_975_010L, null, 402L, 1_795_975_010L));

        clock.advance(Duration.ofSeconds(4));
        ReadChatResponse staleInflightResponse = McpFixtures.readChatResponse(
                101L, "Alice", "alice", "online", null, false, 1, false, null,
                null, null, List.of(), false, null, null, false, 1_795_975_003L, false, "idle", null);
        ConnectorActivityCache.CachedConnectorState preserved =
                cache.reconcileFromReadChat(101L, staleInflightResponse, inflightCallStart);
        // Metadata updates from read_chat, while fresher motor telemetry from webhook is preserved:
        assertThat(preserved.unreadCount()).isEqualTo(1);
        assertThat(preserved.daemonInChat()).isTrue();
        assertThat(preserved.motorPhase()).isEqualTo("viewport_hold");
        assertThat(preserved.effectiveViewportHoldRemainingSec(clock.instant()))
                .isCloseTo(26.0, within(1e-6));
    }

    @Test
    void storesHumanTakeoverUntilAndDecaysHumanActiveFlagOnExpiry() {
        MutableClock clock = new MutableClock(T0);
        ConnectorActivityCache cache = StateWebhookFixtures.connectorActivityCache(clock);
        Instant fuseDeadline = T0.plusSeconds(5);

        cache.recordHumanTakeover(new HumanTakeoverWebhookPayload(
                "human_takeover", 101L, "draft", T0.getEpochSecond(), fuseDeadline.getEpochSecond()));

        ConnectorActivityCache.CachedConnectorState active = cache.findByChatId(101L).orElseThrow();
        assertThat(active.humanActiveInChatRecently()).isTrue();
        assertThat(active.humanTakeoverUntil()).isEqualTo(fuseDeadline.getEpochSecond());
        assertThat(active.lastHumanMessageAt()).isNull();
        assertThat(cache.activeMechanicalTakeoverUntil(101L, clock.instant())).contains(fuseDeadline);

        // Still active 1 second before deadline, even across daemon_activity / peer_message updates.
        clock.advance(Duration.ofSeconds(4));
        cache.recordDaemonActivity(new DaemonActivityWebhookPayload(
                "daemon_activity", 101L, true, false, "viewport_hold", 10.0, null, null, null,
                clock.instant().getEpochSecond()));
        assertThat(cache.findByChatId(101L).orElseThrow().humanActiveInChatRecently()).isTrue();
        assertThat(cache.activeMechanicalTakeoverUntil(101L, clock.instant())).contains(fuseDeadline);

        // At exact deadline (now >= Instant.ofEpochSecond(humanTakeoverUntil)), humanActiveInChatRecently decays to false.
        clock.advance(Duration.ofSeconds(1));
        assertThat(cache.activeMechanicalTakeoverUntil(101L, clock.instant())).isEmpty();
        assertThat(cache.activeEntries().get(101L).humanActiveInChatRecently()).isFalse();
        assertThat(cache.findByChatId(101L).orElseThrow().humanActiveInChatRecently()).isFalse();

        // read_chat reconciliation also decays expired human_takeover_until immediately.
        Instant pastDeadline = clock.instant();
        ReadChatResponse readWithExpiredFuse = new ReadChatResponse(
                101L, "Alice", "alice", "online", null, false, 0, true, T0.getEpochSecond(),
                null, null, List.of(), false, null, null, false, null, false, "idle", null,
                pastDeadline.getEpochSecond());
        ConnectorActivityCache.CachedConnectorState reconciledExpired =
                cache.reconcileFromReadChat(101L, readWithExpiredFuse, clock.instant());
        assertThat(reconciledExpired.humanActiveInChatRecently()).isFalse();
        assertThat(cache.activeMechanicalTakeoverUntil(101L, clock.instant())).isEmpty();

        // read_chat with a future human_takeover_until stays active until that timestamp passes.
        Instant nextDeadline = clock.instant().plusSeconds(5);
        ReadChatResponse readWithActiveFuse = new ReadChatResponse(
                101L, "Alice", "alice", "online", null, false, 0, true, T0.getEpochSecond(),
                null, null, List.of(), false, null, null, false, null, false, "idle", null,
                nextDeadline.getEpochSecond());
        ConnectorActivityCache.CachedConnectorState reconciledActive =
                cache.reconcileFromReadChat(101L, readWithActiveFuse, clock.instant());
        assertThat(reconciledActive.humanActiveInChatRecently()).isTrue();
        assertThat(cache.activeMechanicalTakeoverUntil(101L, clock.instant())).contains(nextDeadline);

        clock.advance(Duration.ofSeconds(6));
        assertThat(cache.findByChatId(101L).orElseThrow().humanActiveInChatRecently()).isFalse();
        assertThat(cache.activeMechanicalTakeoverUntil(101L, clock.instant())).isEmpty();

        // Null human_takeover_until clears stale deadline and retains legacy boolean until reconciled.
        cache.recordHumanTakeover(StateWebhookFixtures.humanTakeover(
                "human_takeover", 101L, "outgoing_message", clock.instant().getEpochSecond()));
        ConnectorActivityCache.CachedConnectorState legacy = cache.findByChatId(101L).orElseThrow();
        assertThat(legacy.humanActiveInChatRecently()).isTrue();
        assertThat(legacy.humanTakeoverUntil()).isNull();
        assertThat(legacy.lastHumanMessageAt()).isEqualTo(clock.instant().getEpochSecond());
        assertThat(cache.activeMechanicalTakeoverUntil(101L, clock.instant())).isEmpty();
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant initial) {
            this.now = initial;
        }

        void advance(Duration d) {
            now = now.plus(d);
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
            return now;
        }
    }
}
