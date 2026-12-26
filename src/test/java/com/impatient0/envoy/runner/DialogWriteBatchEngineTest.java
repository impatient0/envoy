package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmToolCall;
import com.impatient0.envoy.runner.DialogWriteBatchEngine.ActionTailPlan;
import com.impatient0.envoy.runner.DialogWriteBatchEngine.CommittedWrite;
import com.impatient0.envoy.runner.DialogWriteBatchEngine.PrefixCompletion;
import com.impatient0.envoy.testsupport.LlmFixtures;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Direct unit tests for the shared {@link DialogWriteBatchEngine} protocol:
 * write-call validation & canonical deduplication keys, mixed-exclusive rejection,
 * trailing-{@code noop} stripping, strict-prefix deduplication, hybrid prefix pre-validation,
 * per-turn write cap, and mid-batch RPC error slot parity (ADR 0016 §2, §5.4).
 */
class DialogWriteBatchEngineTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private final DialogWriteBatchEngine engine = new DialogWriteBatchEngine(JSON_MAPPER);

    @Test
    void validatesAllWriteToolsAndNormalizesCanonicalDedupKeys() {
        WriteValidationResult msgDefaultMarkRead = engine.validateWriteCall(
                LlmFixtures.toolCall(
                        "c1", "send_message", Map.of("bubbles", List.of(Map.of("text", "  hey  ", "reply_to_msg_id", "#42")))),
                Set.of());
        WriteValidationResult msgExplicitMarkRead = engine.validateWriteCall(
                LlmFixtures.toolCall(
                        "c2",
                        "send_message",
                        Map.of(
                                "mark_read", true,
                                "bubbles", List.of(Map.of("reply_to_msg_id", 42L, "text", "hey")))),
                Set.of());
        assertThat(msgDefaultMarkRead.errorMessage()).isNull();
        assertThat(msgExplicitMarkRead.errorMessage()).isNull();
        assertThat(msgDefaultMarkRead.spec().canonicalArgsKey())
                .isEqualTo(msgExplicitMarkRead.spec().canonicalArgsKey());

        WriteValidationResult reaction = engine.validateWriteCall(
                LlmFixtures.toolCall("c3", "send_reaction", Map.of("msg_id", "#10", "emoji", " 🔥 ")),
                Set.of());
        assertThat(reaction.spec()).isInstanceOfSatisfying(ValidatedWriteSpec.SendReaction.class, sr -> {
            assertThat(sr.msgId()).isEqualTo(10L);
            assertThat(sr.emoji()).isEqualTo(" 🔥 ");
        });

        WriteValidationResult edit = engine.validateWriteCall(
                LlmFixtures.toolCall("c4", "edit_message", Map.of("msg_id", 11L, "text", "fixed")),
                Set.of());
        assertThat(edit.spec()).isInstanceOf(ValidatedWriteSpec.EditMessage.class);

        WriteValidationResult del = engine.validateWriteCall(
                LlmFixtures.toolCall("c5", "delete_message", Map.of("msg_id", 12L)),
                Set.of());
        assertThat(del.spec()).isInstanceOf(ValidatedWriteSpec.DeleteMessage.class);

        WriteValidationResult read = engine.validateWriteCall(
                LlmFixtures.toolCall("c6", "mark_as_read", Map.of("up_to_msg_id", 13L)),
                Set.of());
        assertThat(read.spec()).isInstanceOf(ValidatedWriteSpec.MarkAsRead.class);

        WriteValidationResult badEdit = engine.validateWriteCall(
                LlmFixtures.toolCall("c7", "edit_message", Map.of("msg_id", 11L, "text", "   ")),
                Set.of());
        assertThat(badEdit.spec()).isNull();
        assertThat(badEdit.errorMessage()).contains("msg_id and text are required");
    }

    @Test
    void rejectsExclusiveMixingAndHandlesPostCommitControls() {
        List<LlmToolCall> mixedWriteFirst = List.of(
                LlmFixtures.toolCall("c1", "send_message", Map.of("bubbles", List.of(Map.of("text", "hi")))),
                LlmFixtures.toolCall("c2", "escalate_to_owner", Map.of("reason", "help")));
        LlmContentPart.ToolResultPart[] slots1 = new LlmContentPart.ToolResultPart[2];
        ActionTailPlan plan1 = engine.planActionTail(mixedWriteFirst, 0, List.of(), Set.of(), slots1);
        assertThat(plan1).isEqualTo(new ActionTailPlan.RetryRound(0));
        assertThat(slots1[0].isError()).isTrue();
        assertThat(slots1[1].isError()).isTrue();
        assertThat(slots1[0].content()).contains("cannot be mixed");

        List<LlmToolCall> mixedControlFirst = List.of(
                LlmFixtures.toolCall("c1", "noop", Map.of("reason", "skip")),
                LlmFixtures.toolCall("c2", "send_message", Map.of("bubbles", List.of(Map.of("text", "hi")))));
        LlmContentPart.ToolResultPart[] slots2 = new LlmContentPart.ToolResultPart[2];
        ActionTailPlan plan2 = engine.planActionTail(mixedControlFirst, 0, List.of(), Set.of(), slots2);
        assertThat(plan2).isEqualTo(new ActionTailPlan.RetryRound(0));
        assertThat(slots2[0].isError()).isTrue();
        assertThat(slots2[1].isError()).isTrue();

        List<CommittedWrite> prior = List.of(new CommittedWrite("send_message", "{\"bubbles\":[]}", "job-1"));

        // Retry save_shadow_draft after committed writes is rejected with earlier_calls_already_queued.
        LlmContentPart.ToolResultPart[] draftSlots = new LlmContentPart.ToolResultPart[1];
        ActionTailPlan draftPlan = engine.planActionTail(
                List.of(LlmFixtures.toolCall("d1", "save_shadow_draft", Map.of("bubbles", List.of("hi")))),
                0,
                prior,
                Set.of(),
                draftSlots);
        assertThat(draftPlan).isEqualTo(new ActionTailPlan.RetryRound(0));
        assertThat(draftSlots[0].isError()).isTrue();
        assertThat(draftSlots[0].content()).contains("\"earlier_calls_already_queued\":true");

        // Retry noop after committed writes completes cleanly on the committed writes.
        LlmContentPart.ToolResultPart[] noopSlots = new LlmContentPart.ToolResultPart[1];
        ActionTailPlan noopPlan = engine.planActionTail(
                List.of(LlmFixtures.toolCall("n1", "noop", Map.of("reason", "done"))),
                0,
                prior,
                Set.of(),
                noopSlots);
        assertThat(noopPlan).isEqualTo(new ActionTailPlan.CompletedOnCommittedWrites("send_message"));
        assertThat(noopSlots[0].isError()).isFalse();

        // Retry escalate_to_owner after committed writes is permitted.
        LlmContentPart.ToolResultPart[] escSlots = new LlmContentPart.ToolResultPart[1];
        LlmToolCall escCall = LlmFixtures.toolCall("e1", "escalate_to_owner", Map.of("reason", "need_owner"));
        ActionTailPlan escPlan = engine.planActionTail(List.of(escCall), 0, prior, Set.of(), escSlots);
        assertThat(escPlan).isEqualTo(new ActionTailPlan.ExecuteExclusiveControl(escCall, 0));
    }

    @Test
    void deduplicatesStrictPrefixStripsTrailingNoopsAndSignalsHybridPartialPrefix() throws Exception {
        LlmToolCall msgCall = LlmFixtures.toolCall(
                "c1", "send_message", Map.of("bubbles", List.of(Map.of("text", "hi"))));
        ValidatedWriteSpec msgSpec = engine.validateWriteCall(msgCall, Set.of()).spec();
        List<CommittedWrite> committed = new ArrayList<>(List.of(
                new CommittedWrite(msgSpec.toolName(), msgSpec.canonicalArgsKey(), "job-1")));

        // 1. 100% deduplicated + trailing noop -> CompletedOnCommittedWrites.
        List<LlmToolCall> dedupOnlyCalls = List.of(
                LlmFixtures.toolCall(
                        "r1", "send_message", Map.of("bubbles", List.of(Map.of("text", "hi")), "mark_read", true)),
                LlmFixtures.toolCall("r2", "noop", Map.of("reason", "enough")));
        LlmContentPart.ToolResultPart[] dedupSlots = new LlmContentPart.ToolResultPart[2];
        ActionTailPlan dedupPlan = engine.planActionTail(dedupOnlyCalls, 0, committed, Set.of(), dedupSlots);
        assertThat(dedupPlan).isEqualTo(new ActionTailPlan.CompletedOnCommittedWrites("send_message"));
        JsonNode dedupJson = JSON_MAPPER.readTree(dedupSlots[0].content());
        assertThat(dedupJson.get("status").asString()).isEqualTo("already_queued");
        assertThat(dedupJson.get("deduplicated").asBoolean()).isTrue();
        assertThat(dedupJson.get("job_id").asString()).isEqualTo("job-1");
        assertThat(dedupSlots[1].content()).contains("trailing_noop_after_writes");

        // 2. Hybrid 1 <= P < M: deduped msg + valid reaction + invalid sticker + skipped mark_as_read + trailing noop.
        List<LlmToolCall> hybridCalls = List.of(
                LlmFixtures.toolCall("h0", "send_message", Map.of("bubbles", List.of(Map.of("text", "hi")))),
                LlmFixtures.toolCall("h1", "send_reaction", Map.of("msg_id", 100L, "emoji", "👍")),
                LlmFixtures.toolCall("h2", "send_sticker", Map.of("sticker_id", "hallucinated")),
                LlmFixtures.toolCall("h3", "mark_as_read", Map.of("up_to_msg_id", 100L)),
                LlmFixtures.toolCall("h4", "noop", Map.of()));
        LlmContentPart.ToolResultPart[] hybridSlots = new LlmContentPart.ToolResultPart[5];
        ActionTailPlan hybridPlan = engine.planActionTail(hybridCalls, 0, committed, Set.of("stk_ok"), hybridSlots);
        assertThat(hybridPlan).isInstanceOf(ActionTailPlan.ExecuteWritePrefix.class);
        ActionTailPlan.ExecuteWritePrefix prefix = (ActionTailPlan.ExecuteWritePrefix) hybridPlan;
        assertThat(prefix.netStartIdx()).isEqualTo(1);
        assertThat(prefix.writeEndIdx()).isEqualTo(4);
        assertThat(prefix.validSpecs()).hasSize(1);
        assertThat(prefix.completeBatch()).isFalse();
        assertThat(prefix.invalidStickerIdCount()).isEqualTo(1);
        assertThat(hybridSlots[0].content()).contains("\"deduplicated\":true");

        // Simulate caller executing valid prefix (h1) and calling completeWritePrefix.
        ValidatedWriteSpec reactSpec = prefix.validSpecs().getFirst();
        committed.add(new CommittedWrite(reactSpec.toolName(), reactSpec.canonicalArgsKey(), "job-2"));
        hybridSlots[1] = new LlmContentPart.ToolResultPart("h1", "send_reaction", "{\"status\":\"queued\"}", false);
        PrefixCompletion completion = engine.completeWritePrefix(hybridCalls, prefix, committed, hybridSlots);
        assertThat(completion.turnFinished()).isFalse();
        assertThat(hybridSlots[2].isError()).isTrue();
        assertThat(hybridSlots[2].content())
                .contains("\"earlier_calls_already_queued\":true")
                .contains("\"already_queued_count\":2");
        assertThat(hybridSlots[3].isError()).isTrue();
        assertThat(hybridSlots[3].content()).contains("\"skipped\":true");
        assertThat(hybridSlots[4].isError()).isFalse();
        assertThat(hybridSlots[4].content()).contains("trailing_noop_after_writes");
    }

    @Test
    void enforcesMaxWritesPerTurnAndFillsMidBatchRpcErrorSlots() {
        List<LlmToolCall> twelveCalls = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            twelveCalls.add(LlmFixtures.toolCall(
                    "w" + i, "send_message", Map.of("bubbles", List.of(Map.of("text", "b" + i)))));
        }
        LlmContentPart.ToolResultPart[] slots = new LlmContentPart.ToolResultPart[12];
        ActionTailPlan plan = engine.planActionTail(twelveCalls, 0, List.of(), Set.of(), slots);
        assertThat(plan).isInstanceOfSatisfying(ActionTailPlan.ExecuteWritePrefix.class, p -> {
            assertThat(p.validSpecs()).hasSize(DialogWriteBatchEngine.MAX_WRITES_PER_TURN);
            assertThat(p.completeBatch()).isFalse();
            assertThat(p.trailingValidationError()).contains("Per-turn write limit (10)");
        });

        List<LlmToolCall> rpcCalls = List.of(
                LlmFixtures.toolCall("r0", "send_reaction", Map.of("msg_id", 1L, "emoji", "👍")),
                LlmFixtures.toolCall("r1", "send_message", Map.of("bubbles", List.of(Map.of("text", "yo")))),
                LlmFixtures.toolCall("r2", "mark_as_read", Map.of("up_to_msg_id", 1L)),
                LlmFixtures.toolCall("r3", "noop", Map.of()));
        LlmContentPart.ToolResultPart[] rpcSlots = new LlmContentPart.ToolResultPart[4];
        rpcSlots[0] = new LlmContentPart.ToolResultPart("r0", "send_reaction", "{\"status\":\"queued\"}", false);
        engine.fillMidBatchRpcError(rpcCalls, 1, 3, "upstream timeout", 1, rpcSlots);
        assertThat(rpcSlots[1].isError()).isTrue();
        assertThat(rpcSlots[1].content())
                .contains("upstream timeout")
                .contains("\"earlier_calls_already_queued\":true");
        assertThat(rpcSlots[2].isError()).isTrue();
        assertThat(rpcSlots[2].content()).contains("\"skipped\":true");
        assertThat(rpcSlots[3].isError()).isFalse();
        assertThat(rpcSlots[3].content()).contains("trailing_noop_after_writes");

        assertThat(DialogWriteBatchEngine.buildExecutedActions(
                List.of(new CommittedWrite("send_reaction", "k1", "j1")), "escalate_to_owner", true))
                .containsExactly("send_reaction", "escalate_to_owner");
        assertThat(DialogWriteBatchEngine.buildExecutedActions(List.of(), "noop", false))
                .containsExactly("noop");
    }
}
