package com.impatient0.envoy.eval.alignment;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.ToolCallTrace;
import com.impatient0.envoy.eval.alignment.AlignmentEvalRunner.ResolvedTurnTrace;
import com.impatient0.envoy.eval.alignment.AlignmentEvalRunner.TurnTraceState;
import com.impatient0.envoy.llm.LlmConfiguration;
import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.TurnPromptTrace;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class AlignmentEvalRunnerTest {

    private static final JsonMapper JSON_MAPPER = LlmConfiguration.deterministicJsonMapper();
    private static final long CHAT_ID = 505L;
    private static final Instant T0 = Instant.parse("2026-12-24T16:30:00Z");

    private final ResolvedPolicy policy = loadFriendPolicy();

    @Test
    void warmTurnZeroToolAndTakeoverAbortFallBackToFreshSnapshotAndPreserveSessionCursor() {
        LastPromptSnapshotStore store = new LastPromptSnapshotStore(4);
        CacheSession session = newSession(List.of(
                LlmMessage.userText("msg-1"),
                assistantToolUse("t1-send", "send_message", Map.of("text", "first"), "Turn 1 reasoning"),
                toolResult("t1-send", "send_message", "{\"status\":\"queued\"}", false)));
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0, session.sessionKey(), policy, List.of(), "b1", "b2",
                        List.of(LlmMessage.userText("msg-1")), "b4", 1, "send_message", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(
                                assistantToolUse("t1-send", "send_message", Map.of("text", "first"), "Turn 1 reasoning"),
                                toolResult("t1-send", "send_message", "{\"status\":\"queued\"}", false)),
                        JSON_MAPPER));

        // Turn 1: initial turn reads from CacheSession and records snapshot reference.
        ResolvedTurnTrace turn1 = AlignmentEvalRunner.resolveTurnTrace(
                TurnTraceState.EMPTY,
                Optional.of(session),
                store.findTurnTraceByChatId(CHAT_ID),
                JSON_MAPPER);
        assertThat(turn1.trace().toolCalls()).extracting(ToolCallTrace::toolName).containsExactly("send_message");
        assertThat(turn1.trace().reasoning()).containsExactly("Turn 1 reasoning");
        assertThat(turn1.nextState().lastSessionKey()).isEqualTo(session.sessionKey());
        assertThat(turn1.nextState().lastBlock3Count()).isEqualTo(3);

        // Turn 2: warm zero-tool response skips appending to CacheSession while recording a fresh snapshot.
        List<LlmMessage> turn2PreRound = List.of(
                LlmMessage.userText("msg-1"),
                assistantToolUse("t1-send", "send_message", Map.of("text", "first"), "Turn 1 reasoning"),
                toolResult("t1-send", "send_message", "{\"status\":\"queued\"}", false),
                LlmMessage.userText("msg-2"));
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0.plusSeconds(20), session.sessionKey(), policy, List.of(), "b1", "b2",
                        turn2PreRound, "b4", 1, "noop", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(new LlmContentPart.TextPart("internal draft")),
                                false,
                                "Turn 2 zero-tool reasoning",
                                List.of())),
                        JSON_MAPPER));

        ResolvedTurnTrace turn2 = AlignmentEvalRunner.resolveTurnTrace(
                turn1.nextState(),
                Optional.of(session),
                store.findTurnTraceByChatId(CHAT_ID),
                JSON_MAPPER);
        assertThat(turn2.trace().toolCalls()).isEmpty();
        assertThat(turn2.trace().reasoning()).containsExactly("Turn 2 zero-tool reasoning");
        assertThat(turn2.nextState().lastSessionKey()).isEqualTo(session.sessionKey());
        assertThat(turn2.nextState().lastBlock3Count()).isEqualTo(3);

        // Turn 3: warm multi-round abortedByTakeover skips appending to CacheSession; fallback captures
        // prior round tool+result and aborted final round tool_use+reasoning without leaking Turn 1.
        List<LlmMessage> turn3PreRound = List.of(
                LlmMessage.userText("msg-1"),
                assistantToolUse("t1-send", "send_message", Map.of("text", "first"), "Turn 1 reasoning"),
                toolResult("t1-send", "send_message", "{\"status\":\"queued\"}", false),
                LlmMessage.userText("msg-3"),
                assistantToolUse("t3-mem", "recall_memory", Map.of("query", "eta"), "Turn 3 round 0 reasoning"),
                toolResult("t3-mem", "recall_memory", "{\"facts\":[]}", false));
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0.plusSeconds(40), session.sessionKey(), policy, List.of(), "b1", "b2",
                        turn3PreRound, "b4", 2, "aborted_human_takeover", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(assistantToolUse(
                                "t3-send", "send_message", Map.of("text", "aborted"), "Turn 3 round 1 aborted")),
                        JSON_MAPPER));

        ResolvedTurnTrace turn3 = AlignmentEvalRunner.resolveTurnTrace(
                turn2.nextState(),
                Optional.of(session),
                store.findTurnTraceByChatId(CHAT_ID),
                JSON_MAPPER);
        assertThat(turn3.trace().toolCalls())
                .extracting(ToolCallTrace::toolName)
                .containsExactly("recall_memory", "send_message");
        assertThat(turn3.trace().toolCalls().get(0).result()).isEqualTo("{\"facts\":[]}");
        assertThat(turn3.trace().toolCalls().get(1).result()).isNull();
        assertThat(turn3.trace().reasoning())
                .containsExactly("Turn 3 round 0 reasoning", "Turn 3 round 1 aborted");
        assertThat(turn3.nextState().lastBlock3Count()).isEqualTo(3);

        // Turn 4: normal advancing warm turn appends to CacheSession and slices strictly from preserved cursor.
        session.appendHistoryMessage(LlmMessage.userText("msg-2"));
        session.appendHistoryMessage(LlmMessage.userText("msg-3"));
        session.appendHistoryMessage(LlmMessage.userText("msg-4"));
        session.appendHistoryMessage(
                assistantToolUse("t4-send", "send_message", Map.of("text", "fourth"), "Turn 4 reasoning"));
        session.appendHistoryMessage(toolResult("t4-send", "send_message", "{\"status\":\"queued\"}", false));
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0.plusSeconds(60), session.sessionKey(), policy, List.of(), "b1", "b2",
                        turn3PreRound, "b4", 1, "send_message", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(assistantToolUse(
                                "t4-wrong-if-used", "noop", Map.of("reason", "should_not_use_fallback"), "wrong")),
                        JSON_MAPPER));

        ResolvedTurnTrace turn4 = AlignmentEvalRunner.resolveTurnTrace(
                turn3.nextState(),
                Optional.of(session),
                store.findTurnTraceByChatId(CHAT_ID),
                JSON_MAPPER);
        assertThat(turn4.trace().toolCalls()).extracting(ToolCallTrace::toolName).containsExactly("send_message");
        assertThat(turn4.trace().toolCalls().getFirst().argumentsJson()).contains("fourth");
        assertThat(turn4.trace().reasoning()).containsExactly("Turn 4 reasoning");
        assertThat(turn4.nextState().lastBlock3Count()).isEqualTo(8);
    }

    @Test
    void doesNotLeakStaleSnapshotWhenTurnRecordsNoNewSnapshotOnWarmOrColdPath() {
        LastPromptSnapshotStore store = new LastPromptSnapshotStore(4);
        CacheSession session = newSession(List.of(
                LlmMessage.userText("msg-1"),
                assistantToolUse("t1-send", "send_message", Map.of("text", "first"), "Turn 1 reasoning"),
                toolResult("t1-send", "send_message", "{\"status\":\"queued\"}", false)));
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0, session.sessionKey(), policy, List.of(), "b1", "b2",
                        List.of(LlmMessage.userText("msg-1")), "b4", 1, "send_message", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(
                                assistantToolUse("t1-send", "send_message", Map.of("text", "first"), "Turn 1 reasoning"),
                                toolResult("t1-send", "send_message", "{\"status\":\"queued\"}", false)),
                        JSON_MAPPER));

        ResolvedTurnTrace turn1 = AlignmentEvalRunner.resolveTurnTrace(
                TurnTraceState.EMPTY,
                Optional.of(session),
                store.findTurnTraceByChatId(CHAT_ID),
                JSON_MAPPER);

        // Turn 2: warm turn wrote no snapshot (e.g., pre-LLM escalation or cancelled turn).
        Optional<TurnPromptTrace> staleTrace = store.findTurnTraceByChatId(CHAT_ID);
        ResolvedTurnTrace turn2 = AlignmentEvalRunner.resolveTurnTrace(
                turn1.nextState(),
                Optional.of(session),
                staleTrace,
                JSON_MAPPER);
        assertThat(turn2.trace().toolCalls()).isEmpty();
        assertThat(turn2.trace().reasoning()).isEmpty();

        // Turn 3: cold/evicted turn wrote no snapshot either; must not leak and must reset session cursor.
        ResolvedTurnTrace turn3 = AlignmentEvalRunner.resolveTurnTrace(
                turn2.nextState(),
                Optional.empty(),
                staleTrace,
                JSON_MAPPER);
        assertThat(turn3.trace().toolCalls()).isEmpty();
        assertThat(turn3.trace().reasoning()).isEmpty();
        assertThat(turn3.nextState().lastSessionKey()).isNull();
        assertThat(turn3.nextState().lastBlock3Count()).isZero();
    }

    @Test
    void distinctEqualFieldSnapshotOnSameTimestampIsStillTreatedAsFresh() {
        LastPromptSnapshotStore store = new LastPromptSnapshotStore(4);
        CacheSession session = newSession(List.of(
                LlmMessage.userText("msg-1"),
                assistantToolUse("t1-send", "send_message", Map.of("text", "first"), "Turn 1 reasoning"),
                toolResult("t1-send", "send_message", "{\"status\":\"queued\"}", false)));
        List<LlmMessage> preRound = List.of(LlmMessage.userText("msg-2"));
        List<LastPromptSnapshotStore.SanitizedMessage> postRound = LastPromptSnapshotStore.sanitizeMessages(
                List.of(new LlmMessage(
                        LlmMessage.Role.ASSISTANT,
                        List.of(new LlmContentPart.TextPart("draft")),
                        false,
                        "Repeated zero-tool reasoning",
                        List.of())),
                JSON_MAPPER);

        TurnTraceState initialState = new TurnTraceState(session.sessionKey(), 3, null);
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0, session.sessionKey(), policy, List.of(), "b1", "b2",
                        preRound, "b4", 1, "noop", LlmUsage.ZERO, JSON_MAPPER),
                postRound);
        ResolvedTurnTrace firstFallback = AlignmentEvalRunner.resolveTurnTrace(
                initialState, Optional.of(session), store.findTurnTraceByChatId(CHAT_ID), JSON_MAPPER);
        assertThat(firstFallback.trace().reasoning()).containsExactly("Repeated zero-tool reasoning");

        // Second put creates a new equal-field LastPromptSnapshot instance with the same timestamp.
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0, session.sessionKey(), policy, List.of(), "b1", "b2",
                        preRound, "b4", 1, "noop", LlmUsage.ZERO, JSON_MAPPER),
                postRound);
        ResolvedTurnTrace secondFallback = AlignmentEvalRunner.resolveTurnTrace(
                firstFallback.nextState(), Optional.of(session), store.findTurnTraceByChatId(CHAT_ID), JSON_MAPPER);
        assertThat(secondFallback.trace().reasoning()).containsExactly("Repeated zero-tool reasoning");
    }

    @Test
    void advancingMultiRoundWarmTurnMergesTrailingTextOnlyReasoningWithoutDuplicatingRoundZero() {
        LastPromptSnapshotStore store = new LastPromptSnapshotStore(4);
        CacheSession session = newSession(List.of(
                LlmMessage.userText("msg-1"),
                assistantToolUse("t1-send", "send_message", Map.of("text", "first"), "Turn 1 reasoning"),
                toolResult("t1-send", "send_message", "{\"status\":\"queued\"}", false)));
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0, session.sessionKey(), policy, List.of(), "b1", "b2",
                        List.of(LlmMessage.userText("msg-1")), "b4", 1, "send_message", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(
                                assistantToolUse("t1-send", "send_message", Map.of("text", "first"), "Turn 1 reasoning"),
                                toolResult("t1-send", "send_message", "{\"status\":\"queued\"}", false)),
                        JSON_MAPPER));

        ResolvedTurnTrace turn1 = AlignmentEvalRunner.resolveTurnTrace(
                TurnTraceState.EMPTY,
                Optional.of(session),
                store.findTurnTraceByChatId(CHAT_ID),
                JSON_MAPPER);

        // Turn 2: Round 0 commits recall_memory (advancing CacheSession.appendOnlyHistory()), while
        // Round 1 returns text-only + reasoning without tool calls (stored only in postRoundMessages).
        session.appendHistoryMessage(LlmMessage.userText("msg-2"));
        session.appendHistoryMessage(
                assistantToolUse("t2-mem", "recall_memory", Map.of("query", "eta"), "Turn 2 round 0 reasoning"));
        session.appendHistoryMessage(toolResult("t2-mem", "recall_memory", "{\"facts\":[]}", false));
        List<LlmMessage> turn2PreRound1 = session.appendOnlyHistory();
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0.plusSeconds(20), session.sessionKey(), policy, List.of(), "b1", "b2",
                        turn2PreRound1, "b4", 2, "noop", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(new LlmContentPart.TextPart("internal draft")),
                                false,
                                "Turn 2 round 1 trailing reasoning",
                                List.of())),
                        JSON_MAPPER));

        ResolvedTurnTrace turn2 = AlignmentEvalRunner.resolveTurnTrace(
                turn1.nextState(),
                Optional.of(session),
                store.findTurnTraceByChatId(CHAT_ID),
                JSON_MAPPER);
        assertThat(turn2.trace().toolCalls())
                .extracting(ToolCallTrace::toolName)
                .containsExactly("recall_memory");
        assertThat(turn2.trace().toolCalls().getFirst().result()).isEqualTo("{\"facts\":[]}");
        assertThat(turn2.trace().reasoning())
                .containsExactly("Turn 2 round 0 reasoning", "Turn 2 round 1 trailing reasoning");
        assertThat(turn2.nextState().lastBlock3Count()).isEqualTo(6);

        // Turn 3: Advancing warm turn commits a reasoning-only trailing round (empty parts list).
        session.appendHistoryMessage(LlmMessage.userText("msg-3"));
        session.appendHistoryMessage(
                assistantToolUse("t3-mem", "recall_memory", Map.of("query", "plans"), "Turn 3 round 0 reasoning"));
        session.appendHistoryMessage(toolResult("t3-mem", "recall_memory", "{\"facts\":[]}", false));
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0.plusSeconds(40), session.sessionKey(), policy, List.of(), "b1", "b2",
                        session.appendOnlyHistory(), "b4", 2, "noop", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(),
                                false,
                                "Turn 3 round 1 reasoning only",
                                List.of())),
                        JSON_MAPPER));

        ResolvedTurnTrace turn3 = AlignmentEvalRunner.resolveTurnTrace(
                turn2.nextState(),
                Optional.of(session),
                store.findTurnTraceByChatId(CHAT_ID),
                JSON_MAPPER);
        assertThat(turn3.trace().toolCalls())
                .extracting(ToolCallTrace::toolName)
                .containsExactly("recall_memory");
        assertThat(turn3.trace().reasoning())
                .containsExactly("Turn 3 round 0 reasoning", "Turn 3 round 1 reasoning only");
        assertThat(turn3.nextState().lastBlock3Count()).isEqualTo(9);
    }

    @Test
    void staleTrailingTextOnlySnapshotDoesNotLeakIntoSubsequentAdvancingWarmTurn() {
        LastPromptSnapshotStore store = new LastPromptSnapshotStore(4);
        CacheSession session = newSession(List.of(
                LlmMessage.userText("msg-1"),
                assistantToolUse("t1-send", "send_message", Map.of("text", "first"), "Turn 1 reasoning"),
                toolResult("t1-send", "send_message", "{\"status\":\"queued\"}", false)));
        TurnTraceState state = new TurnTraceState(session.sessionKey(), 3, null);

        // Turn 2: advancing warm turn with trailing text-only reasoning.
        session.appendHistoryMessage(LlmMessage.userText("msg-2"));
        session.appendHistoryMessage(
                assistantToolUse("t2-mem", "recall_memory", Map.of("query", "eta"), "Turn 2 round 0 reasoning"));
        session.appendHistoryMessage(toolResult("t2-mem", "recall_memory", "{\"facts\":[]}", false));
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0.plusSeconds(20), session.sessionKey(), policy, List.of(), "b1", "b2",
                        session.appendOnlyHistory(), "b4", 2, "noop", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(new LlmContentPart.TextPart("draft")),
                                false,
                                "Turn 2 trailing reasoning",
                                List.of())),
                        JSON_MAPPER));
        ResolvedTurnTrace turn2 = AlignmentEvalRunner.resolveTurnTrace(
                state, Optional.of(session), store.findTurnTraceByChatId(CHAT_ID), JSON_MAPPER);
        assertThat(turn2.trace().reasoning())
                .containsExactly("Turn 2 round 0 reasoning", "Turn 2 trailing reasoning");

        // Turn 3: advancing warm turn terminates on a committed tool round with no trailing text-only
        // round and leaves the prior snapshot untouched in the store (same reference identity).
        Optional<TurnPromptTrace> staleTurn2Trace = store.findTurnTraceByChatId(CHAT_ID);
        session.appendHistoryMessage(LlmMessage.userText("msg-3"));
        session.appendHistoryMessage(
                assistantToolUse("t3-send", "send_message", Map.of("text", "third"), "Turn 3 tool reasoning"));
        session.appendHistoryMessage(toolResult("t3-send", "send_message", "{\"status\":\"queued\"}", false));
        ResolvedTurnTrace turn3 = AlignmentEvalRunner.resolveTurnTrace(
                turn2.nextState(), Optional.of(session), staleTurn2Trace, JSON_MAPPER);
        assertThat(turn3.trace().toolCalls()).extracting(ToolCallTrace::toolName).containsExactly("send_message");
        assertThat(turn3.trace().reasoning()).containsExactly("Turn 3 tool reasoning");

        // Turn 4: advancing warm turn writes a fresh committed-tool snapshot whose postRoundMessages
        // holds the committed tool call (not text-only), so it must not duplicate or leak.
        session.appendHistoryMessage(LlmMessage.userText("msg-4"));
        session.appendHistoryMessage(
                assistantToolUse("t4-send", "send_message", Map.of("text", "fourth"), "Turn 4 tool reasoning"));
        session.appendHistoryMessage(toolResult("t4-send", "send_message", "{\"status\":\"queued\"}", false));
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0.plusSeconds(60), session.sessionKey(), policy, List.of(), "b1", "b2",
                        session.appendOnlyHistory().subList(0, 10), "b4", 1, "send_message", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(
                                assistantToolUse("t4-send", "send_message", Map.of("text", "fourth"), "Turn 4 tool reasoning"),
                                toolResult("t4-send", "send_message", "{\"status\":\"queued\"}", false)),
                        JSON_MAPPER));
        ResolvedTurnTrace turn4 = AlignmentEvalRunner.resolveTurnTrace(
                turn3.nextState(), Optional.of(session), store.findTurnTraceByChatId(CHAT_ID), JSON_MAPPER);
        assertThat(turn4.trace().toolCalls()).extracting(ToolCallTrace::toolName).containsExactly("send_message");
        assertThat(turn4.trace().reasoning()).containsExactly("Turn 4 tool reasoning");

        // Turn 5: unrelated fresh trailing text-only snapshot (mismatched session key) must not leak
        // even when previousState.lastSnapshot() is null.
        session.appendHistoryMessage(LlmMessage.userText("msg-5"));
        session.appendHistoryMessage(
                assistantToolUse("t5-send", "send_message", Map.of("text", "fifth"), "Turn 5 tool reasoning"));
        session.appendHistoryMessage(toolResult("t5-send", "send_message", "{\"status\":\"queued\"}", false));
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0.plusSeconds(80), "other-session-key", policy, List.of(), "b1", "b2",
                        session.appendOnlyHistory(), "b4", 2, "noop", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(new LlmContentPart.TextPart("stale")),
                                false,
                                "Unrelated session trailing reasoning",
                                List.of())),
                        JSON_MAPPER));
        TurnTraceState resetSnapshotState = new TurnTraceState(session.sessionKey(), 12, null);
        ResolvedTurnTrace turn5 = AlignmentEvalRunner.resolveTurnTrace(
                resetSnapshotState, Optional.of(session), store.findTurnTraceByChatId(CHAT_ID), JSON_MAPPER);
        assertThat(turn5.trace().toolCalls()).extracting(ToolCallTrace::toolName).containsExactly("send_message");
        assertThat(turn5.trace().reasoning()).containsExactly("Turn 5 tool reasoning");
    }

    @Test
    void coldStartMultiRoundTurnWithTrailingTextOnlyReasoningPreservesExistingBehavior() {
        LastPromptSnapshotStore store = new LastPromptSnapshotStore(4);
        CacheSession session = newSession(List.of(
                LlmMessage.userText("msg-1"),
                assistantToolUse("t1-mem", "recall_memory", Map.of("query", "eta"), "Cold round 0 reasoning"),
                toolResult("t1-mem", "recall_memory", "{\"facts\":[]}", false)));
        store.put(
                RunnerFixtures.promptSnapshot(
                        CHAT_ID, T0, session.sessionKey(), policy, List.of(), "b1", "b2",
                        session.appendOnlyHistory(), "b4", 2, "noop", LlmUsage.ZERO, JSON_MAPPER),
                LastPromptSnapshotStore.sanitizeMessages(
                        List.of(new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(new LlmContentPart.TextPart("draft")),
                                false,
                                "Cold round 1 trailing reasoning",
                                List.of())),
                        JSON_MAPPER));

        ResolvedTurnTrace turn1 = AlignmentEvalRunner.resolveTurnTrace(
                TurnTraceState.EMPTY, Optional.of(session), store.findTurnTraceByChatId(CHAT_ID), JSON_MAPPER);
        assertThat(turn1.trace().toolCalls()).extracting(ToolCallTrace::toolName).containsExactly("recall_memory");
        assertThat(turn1.trace().reasoning()).containsExactly("Cold round 0 reasoning");
    }

    private CacheSession newSession(List<LlmMessage> initialHistory) {
        CacheSession.SessionFingerprint fingerprint = CacheSession.SessionFingerprint.of(policy, List.of());
        return RunnerFixtures.cacheSession(
                CHAT_ID,
                "sess-505",
                "tg-chat-505",
                fingerprint,
                null,
                "b1",
                "b2",
                1L,
                1L,
                T0.getEpochSecond(),
                Map.of(),
                initialHistory,
                T0);
    }

    private static ResolvedPolicy loadFriendPolicy() {
        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        return PolicyResolver.forStaticCatalog(catalog).resolve(CHAT_ID, List.of("friend"));
    }

    private static LlmMessage assistantToolUse(
            String id, String name, Map<String, Object> input, String reasoning) {
        return new LlmMessage(
                LlmMessage.Role.ASSISTANT,
                List.of(LlmFixtures.toolUse(id, name, input)),
                false,
                reasoning,
                List.of());
    }

    private static LlmMessage toolResult(String id, String name, String content, boolean isError) {
        return new LlmMessage(
                LlmMessage.Role.TOOL_RESULT,
                List.of(new LlmContentPart.ToolResultPart(id, name, content, isError)),
                false,
                null,
                List.of());
    }
}
