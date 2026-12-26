package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PromptAssemblerTest {

    private static final Instant NOW = Instant.parse("2026-11-30T01:00:00Z");

    private final PromptAssembler assembler = new PromptAssembler();

    @Test
    void buildBlock4VolatileSuffixRendersRecentlyInChatOnlyWhenTrue() {
        String activeBlock4 = assembler.buildBlock4VolatileSuffix(
                NOW,
                ZoneOffset.UTC,
                1,
                null,
                List.of(),
                null,
                null,
                List.of("[media_gate: escalate reason=large_video msg_id=10]"),
                true,
                null,
                null);

        assertThat(activeBlock4)
                .startsWith("<turn_state>")
                .endsWith("</turn_state>")
                .contains("unread_count: 1")
                .contains("recently_in_chat: true")
                .contains("media_gate_notices:")
                .contains("[media_gate: escalate reason=large_video msg_id=10]");

        String inactiveBlock4 = assembler.buildBlock4VolatileSuffix(
                NOW,
                ZoneOffset.UTC,
                1,
                null,
                List.of(),
                null,
                null,
                List.of(),
                false,
                null,
                null);

        assertThat(inactiveBlock4)
                .contains("unread_count: 1")
                .doesNotContain("recently_in_chat");
    }

    @Test
    void buildBlock4CanonicalAndFiveArgOverloadOmitRecentlyInChatByDefault() {
        String fiveArg = assembler.buildBlock4VolatileSuffix(NOW, ZoneOffset.UTC, 0, null, List.of());
        String wakeBlock4 = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 2, null, List.of(), "scheduled_wake", "{\"k\":1}", List.of(), false, null, null);
        String defaultBlock4 = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 2, null, List.of(), null, null, List.of(), false, null, null);

        assertThat(fiveArg).doesNotContain("recently_in_chat").doesNotContain("active_outbound_job");
        assertThat(wakeBlock4).doesNotContain("recently_in_chat").doesNotContain("active_outbound_job");
        assertThat(defaultBlock4).doesNotContain("recently_in_chat").doesNotContain("active_outbound_job");
        String inChatBlock4 = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 2, null, List.of(), null, null, List.of(), true, null, null);
        assertThat(inChatBlock4).contains("recently_in_chat: true").doesNotContain("active_outbound_job");
    }

    @Test
    void buildBlock4VolatileSuffixSurfacesActiveOutboundJobWhenPresent() {
        OutboundJobRecord inProgress = new OutboundJobRecord(
                "job_abc",
                101L,
                "send_message",
                List.of(new OutboundBubble("first bubble", 399L), OutboundBubble.plain("second bubble")),
                null,
                null,
                true,
                0.65,
                "in_progress",
                List.of(401L),
                null,
                1700000000L,
                1700000001L);

        String block4 = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 1, null, List.of(), null, null, List.of(), true, inProgress, null);
        assertThat(block4)
                .contains("active_outbound_job:")
                .contains("  job_id: job_abc")
                .contains("  job_type: send_message")
                .contains("  status: in_progress")
                .contains("  bubbles: [\"first bubble\" [reply_to=399] | \"second bubble\"]")
                .contains("  sent_msg_ids: [401]");

        OutboundJobRecord queuedNoSentIds = new OutboundJobRecord(
                "job_q",
                101L,
                "send_message",
                List.of(OutboundBubble.plain("omw")),
                null,
                null,
                true,
                0.65,
                "queued",
                List.of(),
                null,
                1700000000L,
                1700000000L);
        String block4Queued = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 1, null, List.of(), null, null, List.of(), false, queuedNoSentIds, null);
        assertThat(block4Queued)
                .contains("  job_id: job_q")
                .contains("  status: queued")
                .doesNotContain("sent_msg_ids:");
    }

    @Test
    void buildBlock4VolatileSuffixEmitsTimeSinceLastMessageOnlyAboveThreshold() {
        String omittedNull = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 0, null, List.of(), "scheduled_wake", null, List.of(), false, null, null);
        String omittedBelow = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 0, null, List.of(), "scheduled_wake", null, List.of(), false, null, 299L);

        assertThat(omittedNull).doesNotContain("time_since_last_message:");
        assertThat(omittedBelow).doesNotContain("time_since_last_message:");

        String exactThreshold = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 0, null, List.of(), "scheduled_wake", null, List.of(), false, null, 300L);
        String multiHour = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 0, null, List.of(), null, null, List.of(), false, null, 7500L);

        assertThat(exactThreshold)
                .contains("current_local_time: Mon, 2026-11-30 01:00 (+00:00)\ntime_since_last_message: 5m\nunread_count: 0");
        assertThat(multiHour)
                .contains("current_local_time: Mon, 2026-11-30 01:00 (+00:00)\ntime_since_last_message: 2h 5m\nunread_count: 0");
    }

    @Test
    void buildBlock4VolatileSuffixEmitsQuoteReplyNudgeForAbortedDraftRecovery() {
        AbortedDraftSummary withSentBubbles = new AbortedDraftSummary(
                "job-abort-sent",
                "aborted_new_message",
                List.of("first thought"),
                List.of("second thought"));
        String block4WithSent = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 1, withSentBubbles, List.of(), null, null, List.of(), true, null, null);
        assertThat(block4WithSent)
                .contains("aborted_draft_recovery:")
                .contains("  sent_bubbles: [\"first thought\"]")
                .contains("  unsent_bubbles: [\"second thought\"]")
                .contains("  hint: sent_bubbles already landed before this interruption; consider setting reply_to_msg_id on your opening bubble when pivoting to an earlier peer message or resuming the split thread (never repeat sent_bubbles).");

        AbortedDraftSummary withoutSentBubbles = new AbortedDraftSummary(
                "job-abort-unsent",
                "aborted_new_message",
                List.of(),
                List.of("never sent"));
        String block4WithoutSent = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 1, withoutSentBubbles, List.of(), null, null, List.of(), true, null, null);
        assertThat(block4WithoutSent)
                .contains("aborted_draft_recovery:")
                .contains("  sent_bubbles: []")
                .contains("  unsent_bubbles: [\"never sent\"]")
                .contains("  hint: Consider setting reply_to_msg_id on your opening bubble if pivoting to an earlier peer message or resuming a split thread after this interruption.")
                .doesNotContain("sent_bubbles already landed");

        String block4NoAbort = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 1, null, List.of(), null, null, List.of(), true, null, null);
        assertThat(block4NoAbort)
                .doesNotContain("aborted_draft_recovery:")
                .doesNotContain("opening bubble");
    }

    @Test
    void dmRuntimeRulesDocumentMode2SoftStallAndMode1SilentEscalation() throws Exception {
        PromptResourceLoader loader = PromptResourceLoader.loadFromConfig("nonexistent-owner-profile.md");
        assertThat(loader.runtimeRules())
                .contains("Mode 2 Soft-Stall")
                .contains("Mode 1 Silent Escalation")
                .contains("[media_gate: escalate ...]")
                .contains("recently_in_chat: true")
                .contains("MUST populate a non-empty `soft_stall_bubbles` array")
                .contains("omit `soft_stall_bubbles`")
                .contains("[ONE-SHOT]")
                .contains("reply_to_msg_id")
                .contains("aborted_draft_recovery")
                .contains("sent_bubbles")
                .doesNotContain("quote-replying is fine")
                .contains("## Owner's Writing Style in This Chat (Imitate This Voice)")
                .contains("## Owner's Writing Style (Reference Template: ...)")
                .contains("\"origin\":\"envoy (proxy)\"")
                .contains("\"origin\":\"owner (human)\"")
                .contains("envoy (proxy)")
                .contains("engage naturally with the peer's questions")
                .doesNotContain("banter, teasing")
                .doesNotContain("repetitive 1-word backchannels")
                .contains("repeating the directive wording verbatim")
                .contains("re-ask an unanswered question")
                .contains("not sure yet...")
                .contains("driving agent")
                .contains("third person")
                .contains("send_sticker")
                .contains("Sticker library:")
                .contains("never invent, guess, or modify sticker IDs")
                .doesNotContainIgnoringCase("hermes");

        String toolsYaml = Files.readString(Path.of("src/main/resources/tools/dialog-tools.yaml"));
        assertThat(toolsYaml)
                .contains("anchoring a bubble keeps the thread clear")
                .contains("active_outbound_job")
                .contains("aborted_draft_recovery")
                .contains("sent_bubbles")
                .contains("interleaved or split threads")
                .contains("Leave reply_to_msg_id unset")
                .doesNotContain("Omit reply_to_msg_id")
                .contains("very last message")
                .contains("latest peer burst as a single unambiguous unit")
                .doesNotContain("You MUST set reply_to_msg_id")
                .doesNotContain("NEVER set reply_to_msg_id")
                .doesNotContain("typing_delay_sec");
    }

    @Test
    void buildBlock2SurfacesOneShotMarkerOnlyForOneShotDirectives() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        Directive oneShot = new Directive(
                "dir-os", null, 101L, "Alice", "Tell Alice 5pm", "Send update", true,
                "active", null, null, null, false, false, null, NOW, NOW, null);
        Directive normal = new Directive(
                "dir-rw", null, 101L, "Alice", "Ask Alice about Friday", "Alice confirms", false,
                "active", null, null, null, false, false, null, NOW, NOW, null);

        String block2 = buildBlock2Mechanical(101L, "Alice", "alice", policy, null, null, List.of(oneShot, normal), List.of());
        assertThat(block2)
                .contains("- [dir-os] [ONE-SHOT] Tell Alice 5pm | definition_of_done: Send update")
                .contains("- [dir-rw] Ask Alice about Friday | definition_of_done: Alice confirms")
                .doesNotContain("[dir-rw] [ONE-SHOT]");
    }

    @Test
    void buildBlock2FramesOwnerStyleAndContactMemoryAndOmitsUnactionableStickerHabits() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        StyleProfile styleProfile = new StyleProfile(
                18,
                303L,
                List.of("😅"),
                List.of("👍"),
                new StyleMetrics(2.15, 19, 0.85, 0.05, 0.10, 0.14, 0.20),
                List.of(
                        new StyleCandidateSnippet(
                                "s1",
                                "reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(100L, "peer", 1_764_320_000L, "yo free tonight?", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(101L, "owner", 1_764_320_010L, "yeah", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(102L, "owner", 1_764_320_012L, "around 8?", null, null, null, List.of(new MessageReaction("🔥", 1, false))))),
                        new StyleCandidateSnippet(
                                "s2",
                                "owner_initiated",
                                List.of(
                                        McpFixtures.styleCandidateMessage(201L, "owner", 1_764_321_000L, "btw check this out", null, null, null, List.of()))),
                        new StyleCandidateSnippet(
                                "s3",
                                "quote_reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(301L, "peer", 1_764_322_000L, "still good for friday?", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(303L, "owner", 1_764_322_015L, "100%", 301L, null, null, List.of())))));
        ContactMemorySnapshot memory =
                new ContactMemorySnapshot("Lives in Berlin.", "Close college friend.", null, null);

        String withoutStickerTool = buildBlock2Mechanical(
                101L,
                "  Alice  ",
                "alice",
                policy,
                styleProfile,
                memory,
                List.of(),
                List.of("read_chat", "send_message", "send_reaction"));

        assertThat(withoutStickerTool)
                .contains("## Owner's Writing Style in This Chat (Imitate This Voice)")
                .doesNotContain("## Frozen Style Profile")
                .contains("## About Alice (Contact Memory Snapshot)")
                .doesNotContain("## Contact Memory Snapshot (Tier 2)")
                .doesNotContain("Knows About the Owner")
                .doesNotContain("### Shared Owner Context")
                .contains("Observed baseline (18 authentic owner turns): 2.15 bubbles/turn, median 19 chars/bubble, 85% lowercase, 5% trailing periods, 10% emoji rate, 20% reaction rate.")
                .doesNotContain("stickers")
                .contains("[multi_bubble_reply]")
                .contains("[#100] peer: yo free tonight?")
                .contains("send_message(bubbles=[{\"text\":\"yeah\"},{\"text\":\"around 8?\"}]) [reactions: 🔥 (peer)]")
                .contains("[owner_opener]\n- [Owner initiated]\n  send_message(bubbles=[{\"text\":\"btw check this out\"}])")
                .contains("[quote_reply]")
                .contains("send_message(bubbles=[{\"text\":\"100%\",\"reply_to_msg_id\":301}])")
                .doesNotContain("- Peer: \"\"");

        String withStickerTool = buildBlock2Mechanical(
                101L,
                "   ",
                null,
                policy,
                styleProfile,
                memory,
                List.of(),
                List.of("read_chat", "send_message", "send_sticker"));

        assertThat(withStickerTool)
                .contains("## About This Contact (Contact Memory Snapshot)")
                .contains("14% stickers");

        String nullDisplayName = buildBlock2Mechanical(
                101L,
                null,
                null,
                policy,
                styleProfile,
                memory,
                List.of(),
                List.of());
        assertThat(nullDisplayName)
                .contains("## About This Contact (Contact Memory Snapshot)")
                .doesNotContain("stickers");
    }

    @Test
    void buildBlock2RendersOwnerInChatAndSharedOwnerContextDistinctly() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));

        ContactMemorySnapshot fullSnapshot = new ContactMemorySnapshot(
                "- Lives in Berlin.",
                "Close college friend.",
                "- Promised coffee Saturday.",
                "Traveling to Lisbon next week.");
        PromptAssembler.AssembledBlock named = assembler.buildBlock2ResolvedWithSpans(
                101L, "Alice", "alice", policy, null, null, false, fullSnapshot, List.of(), List.of(), false, null, List.of());
        assertThat(named.text())
                .contains("## About Alice (Contact Memory Snapshot)\n"
                        + "### Peer Card\n- Lives in Berlin.\n"
                        + "### Working Representation\nClose college friend.\n"
                        + "### What Alice Knows About the Owner (From This Chat)\n- Promised coffee Saturday.\n"
                        + "### Shared Owner Context\nTraveling to Lisbon next week.");
        assertThat(named.sources()).anySatisfy(s -> assertThat(s.sourceId()).isEqualTo("runtime:honcho_tier2"));
        assertThat(named.spans()).anySatisfy(span -> {
            assertThat(span.sourceId()).isEqualTo("runtime:honcho_tier2");
            assertThat(span.text())
                    .contains("### What Alice Knows About the Owner (From This Chat)")
                    .contains("### Shared Owner Context");
        });

        ContactMemorySnapshot ownerOnly = new ContactMemorySnapshot(null, "  ", "- Knows owner runs.", null);
        assertThat(ownerOnly.isEmpty()).isFalse();
        String unnamedOwnerOnly = buildBlock2Mechanical(101L, null, null, policy, null, ownerOnly, List.of(), List.of());
        assertThat(unnamedOwnerOnly)
                .contains("## About This Contact (Contact Memory Snapshot)\n"
                        + "### What This Contact Knows About the Owner (From This Chat)\n- Knows owner runs.")
                .doesNotContain("### Peer Card")
                .doesNotContain("### Working Representation")
                .doesNotContain("### Shared Owner Context");

        ContactMemorySnapshot sharedOnly = new ContactMemorySnapshot(" ", null, "", "Office hours Tue-Thu.");
        assertThat(sharedOnly.isEmpty()).isFalse();
        String sharedOnlyBlock = buildBlock2Mechanical(101L, "Bob", null, policy, null, sharedOnly, List.of(), List.of());
        assertThat(sharedOnlyBlock)
                .contains("## About Bob (Contact Memory Snapshot)\n"
                        + "### Shared Owner Context\nOffice hours Tue-Thu.")
                .doesNotContain("### Peer Card")
                .doesNotContain("### What Bob Knows About the Owner");

        ContactMemorySnapshot allBlank = new ContactMemorySnapshot(null, " ", "", "   ");
        assertThat(allBlank.isEmpty()).isTrue();
        assertThat(buildBlock2Mechanical(101L, "Bob", null, policy, null, allBlank, List.of(), List.of()))
                .doesNotContain("(Contact Memory Snapshot)");
    }

    @Test
    void renderHistoryChunkUsesOwnerHumanAndEnvoyProxyLabels() {
        Map<Long, CacheSession.MessageSnapshot> snapshots = new LinkedHashMap<>();
        List<MessageRecord> initialMessages = List.of(
                msg(1L, false, "peer", "hey", 1_764_320_000L),
                msg(2L, true, "human", "yo", 1_764_320_010L),
                msg(3L, true, "daemon", "omw", 1_764_320_020L));

        String initialChunk = renderFlatHistory(
                initialMessages, snapshots, null, ZoneOffset.UTC, true, Map.of(), Set.of(), Map.of());

        assertThat(initialChunk)
                .contains("<conversation_history>")
                .contains("peer: hey")
                .contains("owner (human): yo")
                .contains("envoy (proxy): omw")
                .doesNotContain("owner (manual):")
                .doesNotContain("envoy (you):");

        List<MessageRecord> incrementalMessages = List.of(
                msg(4L, true, "human", "actually 8pm", 1_764_320_030L),
                msg(5L, false, "peer", "sounds good", 1_764_320_040L),
                msg(6L, true, "daemon", "bet", 1_764_320_050L));

        String deltaChunk = renderFlatHistory(
                incrementalMessages, snapshots, 1_764_320_020L, ZoneOffset.UTC, false, Map.of(), Set.of(), Map.of());

        assertThat(deltaChunk)
                .contains("<new_messages>")
                .contains("owner (human): actually 8pm")
                .contains("peer: sounds good")
                .contains("[delivered #6]")
                .doesNotContain("[owner phone reply]")
                .doesNotContain("envoy (proxy): bet")
                .doesNotContain("[manual owner phone reply]")
                .doesNotContain("envoy (you):");
    }

    private String buildBlock2Mechanical(
            long chatId,
            String displayName,
            String username,
            ResolvedPolicy policy,
            StyleProfile frozenStyleProfile,
            ContactMemorySnapshot memorySnapshot,
            List<Directive> activeDirectives,
            Collection<String> activeToolNames) {
        return assembler.buildBlock2Resolved(
                chatId,
                displayName,
                username,
                policy,
                ResolvedStyleProfile.fromMechanical(frozenStyleProfile, policy.styleSampleTurns()),
                null,
                false,
                memorySnapshot,
                activeDirectives,
                activeToolNames);
    }

    private static String renderFlatHistory(
            List<MessageRecord> rawMessages,
            Map<Long, CacheSession.MessageSnapshot> snapshotIndex,
            Long previousLastTimestampSec,
            ZoneId zoneId,
            boolean initialWake,
            Map<Long, MediaArtifact> mediaArtifacts,
            Set<Long> activeVisualMsgIds,
            Map<String, String> stickerVisualSummariesByStickerId) {
        List<LlmMessage> rendered = HistoryTranscriptRenderer.render(
                rawMessages,
                snapshotIndex,
                previousLastTimestampSec,
                zoneId,
                initialWake,
                mediaArtifacts,
                activeVisualMsgIds,
                stickerVisualSummariesByStickerId,
                List.of(),
                Set.of(),
                0,
                "flat");
        if (rendered.isEmpty()) {
            return "";
        }
        return rendered.stream()
                .flatMap(m -> m.parts().stream())
                .filter(LlmContentPart.TextPart.class::isInstance)
                .map(p -> ((LlmContentPart.TextPart) p).text())
                .reduce((a, b) -> a + "\n" + b)
                .orElse("");
    }

    private static MessageRecord msg(long msgId, boolean isOutgoing, String origin, String text, long timestamp) {
        return new MessageRecord(
                101L, msgId, isOutgoing ? 1L : 2L, isOutgoing, origin, text,
                null, null, null, timestamp, null, null, List.of(), timestamp);
    }

    @Test
    void buildBlock2ResolvedRendersCuratedNotesAndGroupedVerbatimExcerpts() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        CuratedStyleProfile curated = new CuratedStyleProfile(
                List.of(
                        "Switches into casual English slang mid-sentence",
                        "Uses stickers sparingly when teasing"),
                List.of(
                        new CuratedStyleExcerpt(
                                "s2",
                                "quote_reply",
                                "direct reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(201L, "peer", 1_764_320_000L, "you free?", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(202L, "owner", 1_764_320_010L, "Impossiburu", 201L, null, null, List.of(new MessageReaction("👍", 1, false))))),
                        new CuratedStyleExcerpt(
                                "s1",
                                "owner_opener",
                                "casual opener",
                                List.of(
                                        McpFixtures.styleCandidateMessage(105L, "owner", 1_764_310_000L, "yo", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(106L, "owner", 1_764_310_002L, "coffee?", null, null, null, List.of())))),
                List.of("😂"),
                List.of("👍"));
        ResolvedStyleProfile resolved = ResolvedStyleProfile.fromCurated(
                42,
                new StyleMetrics(2.33, 24, 0.12, 0.04, 0.03, 0.06, 0.08),
                curated);

        String withoutStickerOrReaction = assembler.buildBlock2Resolved(
                101L, "Alice", "alice", policy, resolved, null, false, null, List.of(), List.of("read_chat", "send_message"));

        assertThat(withoutStickerOrReaction)
                .contains("## Owner's Writing Style in This Chat (Imitate This Voice)")
                .contains("Observed baseline (42 authentic owner turns): 2.33 bubbles/turn, median 24 chars/bubble, 12% lowercase, 4% trailing periods, 3% emoji rate.")
                .doesNotContain("stickers")
                .doesNotContain("reaction rate")
                .doesNotContain("Top reactions:")
                .doesNotContain("Uses stickers sparingly")
                .doesNotContain("direct reply")
                .doesNotContain("casual opener")
                .contains("Voice & pragmatic notes:\n- The owner: Switches into casual English slang mid-sentence")
                .contains("[owner_opener]\n- [Owner initiated]\n  send_message(bubbles=[{\"text\":\"yo\"},{\"text\":\"coffee?\"}])")
                .contains("[quote_reply]\n- Exchange:\n  [#201] peer: you free?\n  send_message(bubbles=[{\"text\":\"Impossiburu\",\"reply_to_msg_id\":201}]) [reactions: 👍 (peer)]");

        String withReactionOnly = assembler.buildBlock2Resolved(
                101L, "Alice", "alice", policy, resolved, null, false, null, List.of(), List.of("read_chat", "send_message", "send_reaction"));
        assertThat(withReactionOnly)
                .contains("Observed baseline (42 authentic owner turns): 2.33 bubbles/turn, median 24 chars/bubble, 12% lowercase, 4% trailing periods, 3% emoji rate, 8% reaction rate.")
                .contains("Top reactions: 👍")
                .doesNotContain("stickers")
                .doesNotContain("Uses stickers sparingly");

        String withStickerAndReaction = assembler.buildBlock2Resolved(
                101L, "Alice", "alice", policy, resolved, null, false, null, List.of(), List.of("read_chat", "send_sticker", "send_reaction"));
        assertThat(withStickerAndReaction)
                .contains("6% stickers, 8% reaction rate.")
                .contains("- The owner: Uses stickers sparingly when teasing");
    }

    @Test
    void buildBlock2GatesCapabilityNotesWithWordBoundaryGuards() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        CuratedStyleProfile curated = new CuratedStyleProfile(
                List.of(
                        "Uses stickers sparingly when teasing",
                        "Keep sticky reminders concise",
                        "Reacts with 🔥 to jokes",
                        "Avoid reacting to dry pings",
                        "Uses emoji reactions sparingly",
                        "Never overreacts to teasing",
                        "Stay proactive on follow-ups"),
                List.of(new CuratedStyleExcerpt(
                        "s1",
                        "owner_opener",
                        "secret rationale why must not render in block 2",
                        List.of(McpFixtures.styleCandidateMessage(105L, "owner", 1_764_310_000L, "yo", null, null, null, List.of())))),
                List.of("😂"),
                List.of("👍", "🔥"));
        ResolvedStyleProfile resolved = ResolvedStyleProfile.fromCurated(
                20,
                new StyleMetrics(1.5, 12, 0.5, 0.1, 0.2, 0.1, 0.25),
                curated);

        String messageOnly = assembler.buildBlock2Resolved(
                101L, "Alice", "alice", policy, resolved, null, false, null, List.of(), List.of("send_message"));
        assertThat(messageOnly)
                .doesNotContain("stickers")
                .doesNotContain("reaction rate")
                .doesNotContain("Top reactions:")
                .doesNotContain("Uses stickers sparingly")
                .doesNotContain("Reacts with 🔥")
                .doesNotContain("Avoid reacting")
                .doesNotContain("Uses emoji reactions")
                .doesNotContain("secret rationale why")
                .contains("Keep sticky reminders concise")
                .contains("Never overreacts to teasing")
                .contains("Stay proactive on follow-ups");

        String withReaction = assembler.buildBlock2Resolved(
                101L, "Alice", "alice", policy, resolved, null, false, null, List.of(), List.of("send_message", "send_reaction"));
        assertThat(withReaction)
                .contains("25% reaction rate.")
                .contains("Top reactions: 👍 🔥")
                .contains("Reacts with 🔥 to jokes")
                .contains("Avoid reacting to dry pings")
                .contains("Uses emoji reactions sparingly")
                .doesNotContain("Uses stickers sparingly");
    }

    @Test
    void buildBlock2ResolvedRendersEmojiPragmaticsAndStickerLibraryAndRetiresBareTopEmojis() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        CuratedStyleProfile curatedStyle = new CuratedStyleProfile(
                List.of("Keeps banter punchy"),
                List.of(new CuratedStyleExcerpt(
                        "s1",
                        "owner_opener",
                        null,
                        List.of(McpFixtures.styleCandidateMessage(105L, "owner", 1_764_310_000L, "yo", null, null, null, List.of())))),
                List.of("✨", "💀"),
                List.of("👍"));
        ResolvedStyleProfile resolvedStyle = ResolvedStyleProfile.fromCurated(
                30,
                new StyleMetrics(2.0, 20, 0.5, 0.1, 0.15, 0.1, 0.2),
                curatedStyle);

        ResolvedPragmaticsProfile pragmatics = RunnerFixtures.resolvedPragmaticsProfile(
                List.of(
                        new ResolvedPragmaticsProfile.ResolvedSticker(
                                "AgAD_cat_1",
                                "cat_memes",
                                "💀",
                                true,
                                5,
                                "Wide-eyed gray cat staring blankly",
                                "Reacting to cursed deploy news",
                                "deadpan"),
                        new ResolvedPragmaticsProfile.ResolvedSticker(
                                "AgAD_nod_2",
                                null,
                                "👍",
                                false,
                                3,
                                null,
                                "Quick chill confirmation",
                                null),
                        new ResolvedPragmaticsProfile.ResolvedSticker(
                                "AgAD_set_3",
                                "office_pack",
                                null,
                                false,
                                2,
                                "Coffee mug steaming",
                                null,
                                null)),
                List.of(new CuratedEmojiEntry("✨", 9, "Ironic deadpan sarcasm on bad news", false)));

        // Curated style + pragmatics active + send_sticker active: renders Emoji pragmatics & Sticker library, omits bare Top emojis.
        PromptAssembler.AssembledBlock withStickerTool = assembler.buildBlock2ResolvedWithSpans(
                101L,
                "Alice",
                "alice",
                policy,
                resolvedStyle,
                pragmatics,
                true,
                null,
                List.of(),
                List.of(),
                false,
                null,
                List.of("read_chat", "send_message", "send_sticker"));

        assertThat(withStickerTool.text())
                .doesNotContain("Top emojis:")
                .contains("Emoji pragmatics:\n- ✨: Ironic deadpan sarcasm on bad news")
                .contains("Sticker library:\n"
                        + "- AgAD_cat_1 (💀, pack: cat_memes): Wide-eyed gray cat staring blankly - use when: Reacting to cursed deploy news\n"
                        + "- AgAD_nod_2 (👍): use when: Quick chill confirmation\n"
                        + "- AgAD_set_3 (pack: office_pack): Coffee mug steaming");
        assertThat(withStickerTool.sources())
                .anySatisfy(s -> assertThat(s.sourceId()).isEqualTo("runtime:pragmatics_profile_curated"));
        assertThat(withStickerTool.spans())
                .anySatisfy(s -> {
                    assertThat(s.sourceId()).isEqualTo("runtime:pragmatics_profile_curated");
                    assertThat(s.text()).contains("Emoji pragmatics:").contains("Sticker library:");
                });

        // Without send_sticker in activeToolNames: omits Sticker library but still renders Emoji pragmatics and omits bare Top emojis.
        String withoutStickerTool = assembler.buildBlock2Resolved(
                101L,
                "Alice",
                "alice",
                policy,
                resolvedStyle,
                pragmatics,
                true,
                null,
                List.of(),
                List.of("read_chat", "send_message"));
        assertThat(withoutStickerTool)
                .doesNotContain("Top emojis:")
                .doesNotContain("Sticker library:")
                .doesNotContain("AgAD_cat_1")
                .contains("Emoji pragmatics:\n- ✨: Ironic deadpan sarcasm on bad news");

        // Curated style + pragmatics curation enabled even with null pragmatics yet: omits ungrounded bare Top emojis.
        String curatedNoPragmaticsYet = assembler.buildBlock2Resolved(
                101L,
                "Alice",
                "alice",
                policy,
                resolvedStyle,
                null,
                true,
                null,
                List.of(),
                List.of("read_chat", "send_message"));
        assertThat(curatedNoPragmaticsYet)
                .doesNotContain("Top emojis:")
                .doesNotContain("Emoji pragmatics:");

        // Curated style + pragmatics curation disabled: keeps Top emojis as before.
        String curatedPragmaticsDisabled = assembler.buildBlock2Resolved(
                101L,
                "Alice",
                "alice",
                policy,
                resolvedStyle,
                null,
                false,
                null,
                List.of(),
                List.of("read_chat", "send_message"));
        assertThat(curatedPragmaticsDisabled).contains("Top emojis: ✨ 💀");

        // Mechanical fallback + grounded emoji pragmatics: retires bare Top emojis in favor of Emoji pragmatics.
        ResolvedStyleProfile mechanical = new ResolvedStyleProfile(
                false,
                null,
                null,
                25,
                new StyleMetrics(1.8, 16, 0.7, 0.1, 0.1, 0.05, 0.1),
                List.of("✨"),
                List.of(),
                List.of(),
                List.of());
        String mechanicalWithCuratedEmojis = assembler.buildBlock2Resolved(
                101L,
                "Alice",
                "alice",
                policy,
                mechanical,
                pragmatics,
                true,
                null,
                List.of(),
                List.of("read_chat", "send_message"));
        assertThat(mechanicalWithCuratedEmojis)
                .doesNotContain("Top emojis:")
                .contains("Emoji pragmatics:\n- ✨: Ironic deadpan sarcasm on bad news");
    }

    @Test
    void renderHistoryChunkEnrichesStickersFromVisualCacheWithoutDuplicatingArtifactSummary() {
        Map<Long, CacheSession.MessageSnapshot> snapshots = new LinkedHashMap<>();
        MessageRecord cachedOnlySticker = new MessageRecord(
                101L,
                10L,
                2L,
                false,
                "peer",
                null,
                "sticker",
                new MediaMetadata(null, null, "application/x-tgsticker", "💀", 1200L, "AgAD_cat_1", "cat_memes", true),
                null,
                1_764_320_000L,
                null,
                null,
                List.of(),
                1_764_320_000L);
        MessageRecord artifactAlreadySummarizedSticker = new MessageRecord(
                101L,
                11L,
                2L,
                false,
                "peer",
                null,
                "sticker",
                new MediaMetadata(null, null, "image/webp", "🔥", 1400L, "AgAD_fire_2", "fire_pack", false),
                null,
                1_764_320_010L,
                null,
                null,
                List.of(),
                1_764_320_010L);
        MessageRecord activeVisualSticker = new MessageRecord(
                101L,
                12L,
                2L,
                false,
                "peer",
                null,
                "sticker",
                new MediaMetadata(null, null, "image/webp", "😂", 1400L, "AgAD_cat_1", "cat_memes", false),
                null,
                1_764_320_020L,
                null,
                null,
                List.of(),
                1_764_320_020L);

        Map<Long, MediaArtifact> artifacts = Map.of(
                11L,
                new MediaArtifact(
                        101L,
                        11L,
                        "sticker",
                        "image/webp",
                        1400L,
                        null,
                        null,
                        null,
                        "Artifact flame summary",
                        null,
                        "vision-model",
                        NOW,
                        NOW));
        Map<String, String> stickerVisualCache = Map.of(
                "AgAD_cat_1", "Wide-eyed gray cat staring blankly",
                "AgAD_fire_2", "Cache flame summary that must not duplicate");

        String chunk = renderFlatHistory(
                List.of(cachedOnlySticker, artifactAlreadySummarizedSticker, activeVisualSticker),
                snapshots,
                null,
                ZoneOffset.UTC,
                true,
                artifacts,
                java.util.Set.of(12L),
                stickerVisualCache);

        assertThat(chunk)
                .contains("[#10 11-28 08:53] peer: [media: sticker 💀] [visual_summary: Wide-eyed gray cat staring blankly]")
                .contains("[#11 11-28 08:53] peer: [media: sticker 🔥] [visual_summary: Artifact flame summary]")
                .doesNotContain("Cache flame summary that must not duplicate")
                .contains("[#12 11-28 08:53] peer: [media: sticker 😂]");
        assertThat(chunk.substring(chunk.indexOf("[#12"))).doesNotContain("[visual_summary:");
    }

    @Test
    void buildBlock2ResolvedRendersReactionPragmaticsRetiresBareTopReactionsCleanlyAndOrdersReactionSlot() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        CuratedStyleProfile curatedStyle = new CuratedStyleProfile(
                List.of("Reacts quickly with fire or thumbs up"),
                List.of(
                        new CuratedStyleExcerpt(
                                "s_concise",
                                "concise_or_reaction",
                                null,
                                List.of(
                                        McpFixtures.styleCandidateMessage(100L, "peer", 1_764_310_000L, "bet", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(101L, "owner", 1_764_310_005L, "bet", null, null, null, List.of()))),
                        new CuratedStyleExcerpt(
                                "s_reaction",
                                "reaction",
                                null,
                                List.of(
                                        McpFixtures.styleCandidateMessage(
                                                102L,
                                                "peer",
                                                1_764_310_010L,
                                                "booked the ramen place",
                                                null,
                                                null,
                                                null,
                                                List.of(new MessageReaction("🔥", 1, true))))),
                        new CuratedStyleExcerpt(
                                "s_quote",
                                "quote_reply",
                                null,
                                List.of(
                                        McpFixtures.styleCandidateMessage(103L, "peer", 1_764_310_020L, "where?", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(104L, "owner", 1_764_310_025L, "downtown", 103L, null, null, List.of())))),
                List.of("✨"),
                List.of("👍", "🔥"));
        ResolvedStyleProfile resolvedStyle = ResolvedStyleProfile.fromCurated(
                30,
                new StyleMetrics(2.0, 20, 0.5, 0.1, 0.15, 0.1, 0.2),
                curatedStyle);

        // 1. V10 curated reactions + send_reaction active -> renders Reaction pragmatics:, retires bare Top reactions:,
        // and places [reaction] slot after [quote_reply] and before [concise_or_reaction].
        ResolvedPragmaticsProfile withReactions = new ResolvedPragmaticsProfile(
                List.of(),
                List.of(new CuratedEmojiEntry("✨", 9, "Ironic hype", false)),
                List.of(new CuratedReactionEntry("🔥", 6, "Genuine hype on good news or plans", false)),
                true,
                null);
        PromptAssembler.AssembledBlock rendered = assembler.buildBlock2ResolvedWithSpans(
                101L,
                "Alice",
                "alice",
                policy,
                resolvedStyle,
                withReactions,
                true,
                null,
                List.of(),
                List.of(),
                false,
                null,
                List.of("read_chat", "send_message", "send_reaction"));
        assertThat(rendered.text())
                .doesNotContain("Top reactions:")
                .contains("Reaction pragmatics:\n- 🔥: Genuine hype on good news or plans")
                .contains("- Exchange:\n  [#102] peer: booked the ramen place\n  send_reaction(msg_id=102, emoji=\"🔥\")");
        int quoteIdx = rendered.text().indexOf("[quote_reply]");
        int reactionIdx = rendered.text().indexOf("[reaction]");
        int conciseIdx = rendered.text().indexOf("[concise_or_reaction]");
        assertThat(quoteIdx).isPositive();
        assertThat(reactionIdx).isGreaterThan(quoteIdx);
        assertThat(conciseIdx).isGreaterThan(reactionIdx);
        assertThat(rendered.spans()).anySatisfy(span -> {
            assertThat(span.sourceId()).isEqualTo("runtime:pragmatics_profile_curated");
            assertThat(span.text()).contains("Reaction pragmatics:\n- 🔥: Genuine hype on good news or plans");
        });

        // 2. Without send_reaction tool -> omits Reaction pragmatics: AND Top reactions:.
        String withoutReactionTool = assembler.buildBlock2Resolved(
                101L,
                "Alice",
                "alice",
                policy,
                resolvedStyle,
                withReactions,
                true,
                null,
                List.of(),
                List.of("read_chat", "send_message"));
        assertThat(withoutReactionTool)
                .doesNotContain("Top reactions:")
                .doesNotContain("Reaction pragmatics:");

        // 3. Un-migrated V9 row (reactionsCurated = false, reactions = []) -> retains bare Top reactions:
        // even when pragmatics curation is active and style is curated.
        ResolvedPragmaticsProfile legacyV9 = new ResolvedPragmaticsProfile(
                List.of(),
                List.of(new CuratedEmojiEntry("✨", 9, "Ironic hype", false)),
                List.of(),
                false,
                null);
        String v9Retained = assembler.buildBlock2Resolved(
                101L,
                "Alice",
                "alice",
                policy,
                resolvedStyle,
                legacyV9,
                true,
                null,
                List.of(),
                List.of("read_chat", "send_message", "send_reaction"));
        assertThat(v9Retained)
                .contains("Top reactions: 👍 🔥")
                .doesNotContain("Reaction pragmatics:");

        // 4. Curated-empty V10 row (reactions_json = "[]", reactionsCurated = true, pragmaticsCurationActive = true)
        // -> retires bare Top reactions: cleanly without emitting an empty Reaction pragmatics: header.
        ResolvedPragmaticsProfile curatedEmptyReactions = new ResolvedPragmaticsProfile(
                List.of(), List.of(), List.of(), true, null);
        String curatedEmptyBlock2 = assembler.buildBlock2Resolved(
                101L,
                "Alice",
                "alice",
                policy,
                resolvedStyle,
                curatedEmptyReactions,
                true,
                null,
                List.of(),
                List.of("read_chat", "send_message", "send_reaction"));
        assertThat(curatedEmptyBlock2)
                .doesNotContain("Top reactions:")
                .doesNotContain("Reaction pragmatics:");

        // 5. Mechanical fallback + curated reactions -> retires bare Top reactions: in favor of Reaction pragmatics:.
        ResolvedStyleProfile mechanical = new ResolvedStyleProfile(
                false,
                null,
                null,
                25,
                new StyleMetrics(1.8, 16, 0.7, 0.1, 0.1, 0.05, 0.2),
                List.of(),
                List.of("👍", "🔥"),
                List.of(),
                List.of());
        String mechanicalWithReactions = assembler.buildBlock2Resolved(
                101L,
                "Alice",
                "alice",
                policy,
                mechanical,
                withReactions,
                true,
                null,
                List.of(),
                List.of("read_chat", "send_message", "send_reaction"));
        assertThat(mechanicalWithReactions)
                .doesNotContain("Top reactions:")
                .contains("Reaction pragmatics:\n- 🔥: Genuine hype on good news or plans");
    }

    @Test
    void block2ExcerptGatesSendStickerOnGroundedCatalogMembershipEvenWithoutVisualSummary() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        CuratedStyleProfile curatedStyle = new CuratedStyleProfile(
                List.of("Uses stickers occasionally"),
                List.of(new CuratedStyleExcerpt(
                        "s_stk",
                        "reply",
                        "sticker reply",
                        List.of(
                                McpFixtures.styleCandidateMessage(10L, "peer", 1_764_320_000L, "oh no", null, null, null, List.of()),
                                new StyleCandidateMessage(11L, "owner", 1_764_320_010L, null, 10L, "sticker", "😅", "stk_no_vision", "pack_a", false, List.of()),
                                new StyleCandidateMessage(12L, "owner", 1_764_320_012L, null, null, "sticker", "🙈", "stk_ungrounded", "pack_b", false, List.of())))),
                List.of(),
                List.of());
        ResolvedStyleProfile resolvedStyle = ResolvedStyleProfile.fromCurated(
                20, new StyleMetrics(1.5, 18, 0.5, 0.1, 0.1, 0.1, 0.1), curatedStyle);
        // stk_no_vision is in the chat's active grounded catalog, but has null visualSummary.
        ResolvedPragmaticsProfile pragmatics = new ResolvedPragmaticsProfile(
                List.of(new ResolvedPragmaticsProfile.ResolvedSticker(
                        "stk_no_vision", "pack_a", "😅", false, 3, null, "Awkward smile", null)),
                List.of(),
                List.of(),
                true,
                null);

        String block2 = assembler.buildBlock2Resolved(
                101L,
                "Alice",
                "alice",
                policy,
                resolvedStyle,
                pragmatics,
                true,
                null,
                List.of(),
                List.of("read_chat", "send_message", "send_sticker"));

        assertThat(block2)
                .contains("send_sticker(sticker_id=\"stk_no_vision\", reply_to_msg_id=10)")
                .doesNotContain("send_sticker(sticker_id=\"stk_ungrounded\"")
                .contains("[#12] owner (human): [media: sticker 🙈]");
    }

    @Test
    void renderColdStartHistorySplitsBoundedTailWithPureReactionBurstsAndKeepsDaemonInUser() {
        long t0 = 1_764_320_000L;
        List<MessageRecord> history = List.of(
                // Older turn 1 (should stay flat in prefix when N = 2)
                msg(1L, false, "peer", "old question", t0),
                msg(2L, true, "human", "old answer", t0 + 10L),
                // Prior daemon message (must always stay in USER role, never ASSISTANT)
                msg(3L, true, "daemon", "daemon note", t0 + 20L),
                // Tail convertible turn #1: pure reaction-only peer burst (followed 1h later by another peer burst)
                new MessageRecord(
                        101L, 4L, 2L, false, "peer", "booked it!", null, null, null, t0 + 30L,
                        null, null, List.of(new MessageReaction("🔥", 2, true)), t0 + 30L),
                // Tail convertible turn #2: mixed reaction + reply (peer has chosen=true, immediately followed by owner reply)
                new MessageRecord(
                        101L, 5L, 2L, false, "peer", "you ready?", null, null, null, t0 + 3600L,
                        null, null, List.of(new MessageReaction("👍", 1, true)), t0 + 3600L),
                msg(6L, true, "human", "omw now", t0 + 3610L),
                // Trailing peer message awaiting current turn
                msg(7L, false, "peer", "cool see u", t0 + 3620L));

        // 1. N = 0 disables splitting completely -> single flat USER <conversation_history>
        Map<Long, CacheSession.MessageSnapshot> flatSnaps = new LinkedHashMap<>();
        List<LlmMessage> flat = assembler.renderColdStartHistory(
                history, flatSnaps, ZoneOffset.UTC, Map.of(), Set.of(), Map.of(),
                List.of("send_message", "send_reaction"), Set.of(), 0);
        assertThat(flat).hasSize(1);
        assertThat(flat.getFirst().role()).isEqualTo(LlmMessage.Role.USER);
        String flatText = ((LlmContentPart.TextPart) flat.getFirst().parts().getFirst()).text();
        assertThat(flatText)
                .startsWith("<conversation_history>")
                .contains("owner (human): old answer")
                .contains("envoy (proxy): daemon note")
                .contains("owner (human): omw now")
                .contains("[reactions: 🔥x2 (owner+peer)]");

        // 2. N = 2 keeps older turn #1 flat in <conversation_history>, splits pure reaction #4 and owner reply #6
        Map<Long, CacheSession.MessageSnapshot> tailSnaps = new LinkedHashMap<>();
        List<LlmMessage> bounded = assembler.renderColdStartHistory(
                history, tailSnaps, ZoneOffset.UTC, Map.of(), Set.of(), Map.of(),
                List.of("send_message", "send_reaction"), Set.of(), 2);

        // Expected: USER(<conversation_history> #1,#2,#3,#4[🔥 (peer)]), ASSISTANT(send_reaction #4), TOOL_RESULT,
        //           USER(<new_messages> #5[👍 (owner)]), ASSISTANT(send_message #6), TOOL_RESULT,
        //           USER(<new_messages> #7)
        assertThat(bounded).hasSize(7);
        assertThat(bounded.get(0).role()).isEqualTo(LlmMessage.Role.USER);
        String prefixText = ((LlmContentPart.TextPart) bounded.get(0).parts().getFirst()).text();
        assertThat(prefixText)
                .startsWith("<conversation_history>")
                .contains("owner (human): old answer")
                .contains("envoy (proxy): daemon note")
                .contains("peer: booked it! [reactions: 🔥 (peer)]")
                .doesNotContain("🔥x2");

        assertThat(bounded.get(1).role()).isEqualTo(LlmMessage.Role.ASSISTANT);
        LlmContentPart.ToolUsePart reactCall = (LlmContentPart.ToolUsePart) bounded.get(1).parts().getFirst();
        assertThat(reactCall.name()).isEqualTo("send_reaction");
        assertThat(reactCall.synthetic()).isTrue();
        assertThat(reactCall.input()).containsEntry("msg_id", 4L).containsEntry("emoji", "🔥");

        assertThat(bounded.get(2).role()).isEqualTo(LlmMessage.Role.TOOL_RESULT);
        assertThat(((LlmContentPart.ToolResultPart) bounded.get(2).parts().getFirst()).content())
                .isEqualTo("{\"status\":\"sent\",\"origin\":\"owner (human)\"}");

        // Mixed reaction+reply #5 strips owner-chosen reaction from peer line and batches [send_reaction, send_message]
        assertThat(bounded.get(3).role()).isEqualTo(LlmMessage.Role.USER);
        String mixedPeerText = ((LlmContentPart.TextPart) bounded.get(3).parts().getFirst()).text();
        assertThat(mixedPeerText)
                .startsWith("<new_messages>")
                .contains("peer: you ready?")
                .doesNotContain("[reactions:");

        assertThat(bounded.get(4).role()).isEqualTo(LlmMessage.Role.ASSISTANT);
        assertThat(bounded.get(4).parts()).hasSize(2);
        LlmContentPart.ToolUsePart mixedReactCall = (LlmContentPart.ToolUsePart) bounded.get(4).parts().get(0);
        LlmContentPart.ToolUsePart sendCall = (LlmContentPart.ToolUsePart) bounded.get(4).parts().get(1);
        assertThat(mixedReactCall.name()).isEqualTo("send_reaction");
        assertThat(mixedReactCall.synthetic()).isTrue();
        assertThat(mixedReactCall.input()).containsEntry("msg_id", 5L).containsEntry("emoji", "👍");
        assertThat(sendCall.name()).isEqualTo("send_message");
        assertThat(sendCall.synthetic()).isTrue();
        assertThat(sendCall.input().toString()).contains("omw now");
        assertThat(mixedReactCall.id()).isNotEqualTo(sendCall.id());

        assertThat(bounded.get(5).role()).isEqualTo(LlmMessage.Role.TOOL_RESULT);
        assertThat(bounded.get(5).parts()).hasSize(2);
        LlmContentPart.ToolResultPart mixedReactResult = (LlmContentPart.ToolResultPart) bounded.get(5).parts().get(0);
        LlmContentPart.ToolResultPart mixedSendResult = (LlmContentPart.ToolResultPart) bounded.get(5).parts().get(1);
        assertThat(mixedReactResult.toolUseId()).isEqualTo(mixedReactCall.id());
        assertThat(mixedReactResult.content()).isEqualTo("{\"status\":\"sent\",\"origin\":\"owner (human)\"}");
        assertThat(mixedSendResult.toolUseId()).isEqualTo(sendCall.id());
        assertThat(mixedSendResult.content()).isEqualTo("{\"status\":\"sent\",\"origin\":\"owner (human)\",\"msg_ids\":[6]}");

        assertThat(bounded.get(6).role()).isEqualTo(LlmMessage.Role.USER);
        String trailingPeer = ((LlmContentPart.TextPart) bounded.get(6).parts().getFirst()).text();
        assertThat(trailingPeer).contains("peer: cool see u");

        // Snapshot index retains the full original reaction signature for #4 and #5 so future deltas stay accurate.
        assertThat(tailSnaps.get(4L).reactionsSignature()).isEqualTo("🔥x2 (owner+peer)");
        assertThat(tailSnaps.get(5L).reactionsSignature()).isEqualTo("👍 (owner)");
    }

    @Test
    void renderColdStartHistorySplitsConsecutiveOwnerRunsAcrossTimeGaps() {
        long tNight = Instant.parse("2026-11-30T23:17:00Z").getEpochSecond();
        long tMorning = Instant.parse("2026-12-01T09:04:00Z").getEpochSecond();
        List<MessageRecord> history = List.of(
                msg(1L, false, "peer", "heading to bed", tNight - 30L),
                msg(2L, true, "human", "good night", tNight),
                msg(3L, true, "human", "good morning", tMorning));

        Map<Long, CacheSession.MessageSnapshot> snaps = new LinkedHashMap<>();
        List<LlmMessage> rendered = assembler.renderColdStartHistory(
                history, snaps, ZoneOffset.UTC, Map.of(), Set.of(), Map.of(),
                List.of("send_message"), Set.of(), 5);

        // Expected: USER(<conversation_history> #1), ASSISTANT(#2), TOOL_RESULT,
        //           USER(<new_messages> [time gap: 9h 47m]), ASSISTANT(#3), TOOL_RESULT
        assertThat(rendered).hasSize(6);
        assertThat(rendered.get(0).role()).isEqualTo(LlmMessage.Role.USER);
        assertThat(rendered.get(1).role()).isEqualTo(LlmMessage.Role.ASSISTANT);
        LlmContentPart.ToolUsePart nightCall = (LlmContentPart.ToolUsePart) rendered.get(1).parts().getFirst();
        assertThat(nightCall.input().toString()).contains("good night").doesNotContain("good morning");

        assertThat(rendered.get(2).role()).isEqualTo(LlmMessage.Role.TOOL_RESULT);
        assertThat(rendered.get(3).role()).isEqualTo(LlmMessage.Role.USER);
        String gapUserText = ((LlmContentPart.TextPart) rendered.get(3).parts().getFirst()).text();
        assertThat(gapUserText).isEqualTo("<new_messages>\n[time gap: 9h 47m]\n</new_messages>");

        assertThat(rendered.get(4).role()).isEqualTo(LlmMessage.Role.ASSISTANT);
        LlmContentPart.ToolUsePart morningCall = (LlmContentPart.ToolUsePart) rendered.get(4).parts().getFirst();
        assertThat(morningCall.input().toString()).contains("good morning").doesNotContain("good night");
        assertThat(rendered.get(5).role()).isEqualTo(LlmMessage.Role.TOOL_RESULT);
    }

    @Test
    void renderColdStartHistoryBatchesReactionsTextAndStickersInChronologicalOrder() {
        long t0 = 1_764_320_000L;
        List<MessageRecord> history = List.of(
                // Older prefix turn (outside N = 2 tail)
                msg(1L, false, "peer", "old msg", t0),
                msg(2L, true, "human", "old reply", t0 + 10L),
                // Tail turn #1: [send_sticker, send_message]
                new MessageRecord(
                        101L, 3L, 2L, false, "peer", "look at this", null, null, null, t0 + 20L,
                        null, null, List.of(), t0 + 20L),
                stickerMsg(4L, "human", "stk_hi", t0 + 25L, null),
                msg(5L, true, "human", "haha nice", t0 + 26L),
                // Tail turn #2: preceding peer burst with chosen reactions (one count=2, one count=1) + [text, sticker, text] + ungrounded photo
                new MessageRecord(
                        101L, 6L, 2L, false, "peer", "got the tickets", null, null, null, t0 + 40L,
                        null, null, List.of(new MessageReaction("🔥", 2, true)), t0 + 40L),
                new MessageRecord(
                        101L, 7L, 2L, false, "peer", "front row", null, null, null, t0 + 42L,
                        null, null, List.of(new MessageReaction("👍", 1, true)), t0 + 42L),
                msg(8L, true, "human", "no way", t0 + 45L),
                stickerMsg(9L, "human", "stk_hype", t0 + 46L, 7L),
                msg(10L, true, "human", "legend", t0 + 47L),
                new MessageRecord(
                        101L, 11L, 1L, true, "human", null, "photo",
                        new MediaMetadata(null, null, "image/jpeg", null, 1024L, null, null, false),
                        null, t0 + 48L, null, null, List.of(), t0 + 48L));

        Map<Long, CacheSession.MessageSnapshot> snaps = new LinkedHashMap<>();
        List<LlmMessage> rendered = assembler.renderColdStartHistory(
                history,
                snaps,
                ZoneOffset.UTC,
                Map.of(),
                Set.of(),
                Map.of(),
                List.of("send_message", "send_sticker", "send_reaction"),
                Set.of("stk_hi", "stk_hype"),
                2);

        // Expected: USER(#1,#2,#3), ASSISTANT(send_sticker(stk_hi), send_message("haha nice")), TOOL_RESULT,
        //           USER(#6[🔥 (peer)], #7[no reactions]), ASSISTANT(react #6, react #7, send_message("no way"), send_sticker("stk_hype"), send_message("legend")), TOOL_RESULT,
        //           USER(#11 photo)
        assertThat(rendered).hasSize(7);
        assertThat(rendered.get(1).role()).isEqualTo(LlmMessage.Role.ASSISTANT);
        List<String> turn1ToolNames = rendered.get(1).parts().stream()
                .map(LlmContentPart.ToolUsePart.class::cast)
                .map(LlmContentPart.ToolUsePart::name)
                .toList();
        assertThat(turn1ToolNames).containsExactly("send_sticker", "send_message");

        String peerBurst2Text = ((LlmContentPart.TextPart) rendered.get(3).parts().getFirst()).text();
        assertThat(peerBurst2Text)
                .contains("peer: got the tickets [reactions: 🔥 (peer)]")
                .contains("peer: front row\n")
                .doesNotContain("🔥x2")
                .doesNotContain("👍");

        assertThat(rendered.get(4).role()).isEqualTo(LlmMessage.Role.ASSISTANT);
        List<LlmContentPart.ToolUsePart> turn2Calls = rendered.get(4).parts().stream()
                .map(LlmContentPart.ToolUsePart.class::cast)
                .toList();
        assertThat(turn2Calls)
                .extracting(LlmContentPart.ToolUsePart::name)
                .containsExactly("send_reaction", "send_reaction", "send_message", "send_sticker", "send_message");
        assertThat(turn2Calls.get(0).input()).containsEntry("msg_id", 6L).containsEntry("emoji", "🔥");
        assertThat(turn2Calls.get(1).input()).containsEntry("msg_id", 7L).containsEntry("emoji", "👍");
        assertThat(turn2Calls.get(2).input().toString()).contains("no way");
        assertThat(turn2Calls.get(3).input()).containsEntry("sticker_id", "stk_hype").containsEntry("reply_to_msg_id", 7L);
        assertThat(turn2Calls.get(4).input().toString()).contains("legend");
        assertThat(turn2Calls).allMatch(LlmContentPart.ToolUsePart::synthetic);

        assertThat(rendered.get(5).role()).isEqualTo(LlmMessage.Role.TOOL_RESULT);
        assertThat(rendered.get(5).parts()).hasSize(5);
        assertThat(((LlmContentPart.ToolResultPart) rendered.get(5).parts().get(3)).content())
                .isEqualTo("{\"status\":\"sent\",\"origin\":\"owner (human)\",\"msg_ids\":[9]}");

        String trailingMedia = ((LlmContentPart.TextPart) rendered.get(6).parts().getFirst()).text();
        assertThat(trailingMedia).contains("owner (human): [media: photo]");
    }

    @Test
    void renderColdStartHistoryDoesNotDropChosenReactionBeforeNonConvertibleOwnerMedia() {
        long t0 = 1_764_320_000L;
        List<MessageRecord> history = List.of(
                new MessageRecord(
                        101L, 1L, 2L, false, "peer", "check this", null, null, null, t0,
                        null, null, List.of(new MessageReaction("❤️", 1, true)), t0),
                new MessageRecord(
                        101L, 2L, 1L, true, "human", null, "photo",
                        new MediaMetadata(null, null, "image/jpeg", null, 1024L, null, null, false),
                        null, t0 + 10L, null, null, List.of(), t0 + 10L));

        List<LlmMessage> rendered = assembler.renderColdStartHistory(
                history,
                new LinkedHashMap<>(),
                ZoneOffset.UTC,
                Map.of(),
                Set.of(),
                Map.of(),
                List.of("send_message", "send_reaction"),
                Set.of(),
                5);

        assertThat(rendered).hasSize(4);
        assertThat(rendered.get(1).role()).isEqualTo(LlmMessage.Role.ASSISTANT);
        LlmContentPart.ToolUsePart reactCall = (LlmContentPart.ToolUsePart) rendered.get(1).parts().getFirst();
        assertThat(reactCall.name()).isEqualTo("send_reaction");
        assertThat(reactCall.input()).containsEntry("msg_id", 1L).containsEntry("emoji", "❤️");
        assertThat(((LlmContentPart.TextPart) rendered.get(3).parts().getFirst()).text())
                .contains("owner (human): [media: photo]");
    }

    @Test
    void buildBlock2ResolvedPreservesChronologicalOrderAcrossTextAndStickersInExcerpts() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        CuratedStyleProfile curatedStyle = new CuratedStyleProfile(
                List.of("Mixes stickers and short bubbles"),
                List.of(
                        new CuratedStyleExcerpt(
                                "s_sticker_first",
                                "reply",
                                null,
                                List.of(
                                        McpFixtures.styleCandidateMessage(10L, "peer", 1_764_320_000L, "morning", null, null, null, List.of()),
                                        new StyleCandidateMessage(11L, "owner", 1_764_320_005L, null, null, "sticker", "☀️", "stk_sun", "pack_a", false, List.of()),
                                        McpFixtures.styleCandidateMessage(12L, "owner", 1_764_320_006L, "rise and shine", null, null, null, List.of()))),
                        new CuratedStyleExcerpt(
                                "s_sandwiched",
                                "multi_bubble_reply",
                                null,
                                List.of(
                                        McpFixtures.styleCandidateMessage(
                                                20L, "peer", 1_764_320_100L, "we won!", null, null, null,
                                                List.of(new MessageReaction("🔥", 1, true))),
                                        McpFixtures.styleCandidateMessage(21L, "owner", 1_764_320_105L, "wait fr?", null, null, null, List.of()),
                                        new StyleCandidateMessage(22L, "owner", 1_764_320_106L, null, null, "sticker", "🎉", "stk_party", "pack_a", false, List.of()),
                                        McpFixtures.styleCandidateMessage(23L, "owner", 1_764_320_107L, "lets gooo", null, null, null, List.of())))),
                List.of(),
                List.of());
        ResolvedStyleProfile resolvedStyle = ResolvedStyleProfile.fromCurated(
                20, new StyleMetrics(2.0, 14, 0.9, 0.0, 0.1, 0.2, 0.2), curatedStyle);
        ResolvedPragmaticsProfile pragmatics = new ResolvedPragmaticsProfile(
                List.of(
                        new ResolvedPragmaticsProfile.ResolvedSticker(
                                "stk_sun", "pack_a", "☀️", false, 2, "Smiling sun", "Morning greeting", null),
                        new ResolvedPragmaticsProfile.ResolvedSticker(
                                "stk_party", "pack_a", "🎉", false, 2, "Party popper", "Celebration", null)),
                List.of(),
                List.of(),
                true,
                null);

        String block2 = assembler.buildBlock2Resolved(
                101L,
                "Alice",
                "alice",
                policy,
                resolvedStyle,
                pragmatics,
                true,
                null,
                List.of(),
                List.of("read_chat", "send_message", "send_sticker", "send_reaction"));

        assertThat(block2)
                .contains("  [#10] peer: morning\n"
                        + "  send_sticker(sticker_id=\"stk_sun\")\n"
                        + "  send_message(bubbles=[{\"text\":\"rise and shine\"}])")
                .contains("  [#20] peer: we won!\n"
                        + "  send_reaction(msg_id=20, emoji=\"🔥\")\n"
                        + "  send_message(bubbles=[{\"text\":\"wait fr?\"}])\n"
                        + "  send_sticker(sticker_id=\"stk_party\")\n"
                        + "  send_message(bubbles=[{\"text\":\"lets gooo\"}])");
    }

    private static MessageRecord stickerMsg(long msgId, String origin, String stickerId, long ts, Long replyToMsgId) {
        return new MessageRecord(
                101L,
                msgId,
                "human".equals(origin) ? 1L : 2L,
                "human".equals(origin),
                origin,
                null,
                "sticker",
                new MediaMetadata(null, null, "image/webp", "🙂", 128L, stickerId, "pack_a", false),
                replyToMsgId,
                ts,
                null,
                null,
                List.of(),
                ts);
    }

    @Test
    void renderHistoryChunkWarmTurnCompactsDaemonMessagesAndPreservesReactions() {
        Map<Long, CacheSession.MessageSnapshot> snapshots = new LinkedHashMap<>();
        long t0 = 1_764_320_000L;
        List<MessageRecord> warmMessages = List.of(
                msg(10L, true, "daemon", "first bubble", t0),
                msg(11L, true, "daemon", "second bubble", t0 + 1L),
                new MessageRecord(
                        101L, 12L, 1L, true, "daemon", "reacted bubble", null, null, null, t0 + 2L,
                        null, null, List.of(new MessageReaction("❤️", 1, false)), t0 + 2L),
                msg(13L, false, "peer", "got it", t0 + 10L));

        String chunk = renderFlatHistory(
                warmMessages, snapshots, t0 - 5L, ZoneOffset.UTC, false, Map.of(), Set.of(), Map.of());

        assertThat(chunk)
                .contains("[delivered #10, #11]")
                .contains("[delivered #12] [reactions: ❤️ (peer)]")
                .contains("peer: got it")
                .doesNotContain("first bubble")
                .doesNotContain("second bubble")
                .doesNotContain("reacted bubble");
    }

    @Test
    void rendersLibraryReferenceTemplateWithAntiBleedGuardDedicatedSpansAndToolpackGating() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("client"));

        CuratedStyleProfile libCurated = new CuratedStyleProfile(
                List.of("Keep greetings brief and polite", "Uses reaction 👍 on scheduling confirmations"),
                List.of(new CuratedStyleExcerpt(
                        "ex1",
                        "reply",
                        "clean status update",
                        List.of(
                                McpFixtures.styleCandidateMessage(1L, "peer", 100L, "status on [Project]?", null, null, null, List.of(new MessageReaction("👍", 1, true))),
                                McpFixtures.styleCandidateMessage(2L, "owner", 110L, "sent over the deck!", 1L, null, null, List.of())))),
                List.of("🙂"),
                List.of("👍"));
        ResolvedStyleProfile libraryStyle = ResolvedStyleProfile.fromLibrary(
                "client-warm", "Client Warm", 0, null, libCurated);
        ResolvedPragmaticsProfile libraryPragmatics = new ResolvedPragmaticsProfile(
                List.of(new ResolvedPragmaticsProfile.ResolvedSticker(
                        "stk_wave", "pack_work", "👋", false, 2, "Waving hand", "Friendly opener", null)),
                List.of(new CuratedEmojiEntry("🙂", 4, "Warm polite smile", false)),
                List.of(new CuratedReactionEntry("👍", 6, "Confirming receipt", false)),
                true,
                "client-warm");

        PromptAssembler.AssembledBlock withoutStickerTool = assembler.buildBlock2ResolvedWithSpans(
                101L,
                "Dana",
                "dana_co",
                policy,
                libraryStyle,
                libraryPragmatics,
                false,
                null,
                List.of(),
                List.of(),
                false,
                null,
                List.of("read_chat", "send_message", "send_reaction"));

        assertThat(withoutStickerTool.text())
                .contains("## Owner's Writing Style (Reference Template: Client Warm)")
                .contains("NEVER copy names, placeholders, or topics from these reference examples into the current chat")
                .contains("Keep greetings brief and polite")
                .contains("Emoji pragmatics:\n- 🙂: Warm polite smile")
                .contains("Reaction pragmatics:\n- 👍: Confirming receipt")
                .contains("send_reaction(msg_id=1, emoji=\"👍\")")
                .doesNotContain("Sampled authentic owner turns: 0")
                .doesNotContain("Sticker library:")
                .doesNotContain("stk_wave");
        assertThat(withoutStickerTool.spans()).anySatisfy(span -> {
            assertThat(span.sourceId()).isEqualTo("runtime:style_library_profile");
            assertThat(span.text()).contains("Reference Template: Client Warm");
        });
        assertThat(withoutStickerTool.spans()).anySatisfy(span -> {
            assertThat(span.sourceId()).isEqualTo("runtime:pragmatics_library_profile");
            assertThat(span.text()).contains("Reaction pragmatics:");
        });

        PromptAssembler.AssembledBlock withoutReactionTool = assembler.buildBlock2ResolvedWithSpans(
                101L,
                "Dana",
                "dana_co",
                policy,
                libraryStyle,
                libraryPragmatics,
                false,
                null,
                List.of(),
                List.of(),
                false,
                null,
                List.of("read_chat", "send_message", "send_sticker"));
        assertThat(withoutReactionTool.text())
                .contains("Sticker library:\n- stk_wave")
                .doesNotContain("Reaction pragmatics:")
                .doesNotContain("send_reaction(")
                .doesNotContain("Uses reaction 👍");
    }

    @Test
    void buildBlock1WithSpansDistinguishesSqliteOverrideAndFileBaselineProvenance() {
        String plain = assembler.buildBlock1("Runtime rules.", "Name: Ivan");
        PromptAssembler.AssembledBlock fileBlock =
                assembler.buildBlock1WithSpans("Runtime rules.", "Name: Ivan", PromptResourceLoader.SOURCE_FILE);
        PromptAssembler.AssembledBlock sqliteBlock =
                assembler.buildBlock1WithSpans("Runtime rules.", "Name: Ivan", PromptResourceLoader.SOURCE_SQLITE);

        assertThat(fileBlock.text()).isEqualTo(plain);
        assertThat(sqliteBlock.text()).isEqualTo(plain);

        assertThat(fileBlock.sources()).extracting(
                        LastPromptSnapshotStore.OriginSource::sourceId,
                        LastPromptSnapshotStore.OriginSource::label,
                        LastPromptSnapshotStore.OriginSource::kind)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "static:runtime_rules", "classpath · prompts/dm-runtime-rules.md", "static"),
                        org.assertj.core.groups.Tuple.tuple(
                                "static:owner_profile", "file · config/owner-profile.md", "static"));

        assertThat(sqliteBlock.sources()).extracting(
                        LastPromptSnapshotStore.OriginSource::sourceId,
                        LastPromptSnapshotStore.OriginSource::label,
                        LastPromptSnapshotStore.OriginSource::kind)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "static:runtime_rules", "classpath · prompts/dm-runtime-rules.md", "static"),
                        org.assertj.core.groups.Tuple.tuple(
                                "static:owner_profile", "envoy.db · owner_profile (override)", "db"));

        PromptAssembler.AssembledBlock emptyOwner =
                assembler.buildBlock1WithSpans("Runtime rules.", "", PromptResourceLoader.SOURCE_SQLITE);
        assertThat(emptyOwner.text()).isEqualTo("Runtime rules.");
        assertThat(emptyOwner.sources())
                .extracting(LastPromptSnapshotStore.OriginSource::sourceId)
                .containsExactly("static:runtime_rules");
    }

    @Test
    void renderWarmHistoryUnifiesV4TurnsCompactsDaemonAndNeverEmitsPhonePrefix() {
        long t0 = 1_764_320_000L;
        Map<Long, CacheSession.MessageSnapshot> snapshots = new LinkedHashMap<>();
        MessageRecord priorPeer = msg(1L, false, "peer", "old msg", t0);
        snapshots.put(1L, CacheSession.MessageSnapshot.from(priorPeer));

        List<MessageRecord> delta = List.of(
                // Edited already-seen peer message
                new MessageRecord(
                        101L, 1L, 2L, false, "peer", "old msg edited", null, null, null, t0,
                        t0 + 5L, null, List.of(), t0),
                // Delivered daemon bubbles (must compact to [delivered #2, #3])
                msg(2L, true, "daemon", "sure", t0 + 10L),
                msg(3L, true, "daemon", "omw", t0 + 11L),
                // Preceding peer message with chosen reaction + manual human multi-bubble + grounded sticker + non-grounded photo
                new MessageRecord(
                        101L, 4L, 2L, false, "peer", "grab coffee?", null, null, null, t0 + 20L,
                        null, null, List.of(new MessageReaction("👍", 1, true)), t0 + 20L),
                msg(5L, true, "human", "yeah!", t0 + 30L),
                stickerMsg(6L, "human", "stk_hi", t0 + 31L, null),
                new MessageRecord(
                        101L, 7L, 1L, true, "human", null, "photo",
                        new MediaMetadata(null, null, "image/jpeg", null, 1024L, null, null, false),
                        null, t0 + 32L, null, null, List.of(), t0 + 32L),
                // Gap >= 300s splits next owner burst + trailing pure-reaction peer message
                msg(8L, true, "human", "actually 15m late", t0 + 400L),
                new MessageRecord(
                        101L, 9L, 2L, false, "peer", "np at all", null, null, null, t0 + 410L,
                        null, null, List.of(new MessageReaction("❤️", 1, true)), t0 + 410L));

        List<LlmMessage> warm = assembler.renderWarmHistory(
                delta,
                snapshots,
                t0,
                ZoneOffset.UTC,
                Map.of(),
                Set.of(),
                Map.of(),
                List.of("send_message", "send_reaction", "send_sticker"),
                Set.of("stk_hi"),
                Integer.MAX_VALUE,
                3);

        // Expected:
        // 0: USER (<new_messages>: delta #1, [delivered #2, #3], peer #4 without 👍)
        // 1: ASSISTANT (send_reaction #4, send_message "yeah!", send_sticker "stk_hi")
        // 2: TOOL_RESULT (all origin="owner (human)", status="sent")
        // 3: USER (<new_messages>: owner (human) [media: photo] #7, [time gap: 6m])
        // 4: ASSISTANT (send_message "actually 15m late")
        // 5: TOOL_RESULT
        // 6: USER (<new_messages>: peer #9 without ❤️)
        // 7: ASSISTANT (send_reaction #9)
        // 8: TOOL_RESULT
        assertThat(warm).hasSize(9);

        String user0 = ((LlmContentPart.TextPart) warm.get(0).parts().getFirst()).text();
        assertThat(user0)
                .startsWith("<new_messages>")
                .contains("[message delta #1] edited_text=\"old msg edited\"")
                .contains("[delivered #2, #3]")
                .contains("peer: grab coffee?")
                .doesNotContain("[owner phone reply]")
                .doesNotContain("👍");

        LlmContentPart.ToolUsePart firstWarmCall = (LlmContentPart.ToolUsePart) warm.get(1).parts().getFirst();
        assertThat(firstWarmCall.id()).startsWith("hist_warm_3_0_");
        assertThat(warm.get(1).parts())
                .map(LlmContentPart.ToolUsePart.class::cast)
                .extracting(LlmContentPart.ToolUsePart::name)
                .containsExactly("send_reaction", "send_message", "send_sticker");
        assertThat(warm.get(2).parts())
                .map(LlmContentPart.ToolResultPart.class::cast)
                .extracting(LlmContentPart.ToolResultPart::content)
                .containsExactly(
                        "{\"status\":\"sent\",\"origin\":\"owner (human)\"}",
                        "{\"status\":\"sent\",\"origin\":\"owner (human)\",\"msg_ids\":[5]}",
                        "{\"status\":\"sent\",\"origin\":\"owner (human)\",\"msg_ids\":[6]}");

        String user3 = ((LlmContentPart.TextPart) warm.get(3).parts().getFirst()).text();
        assertThat(user3)
                .startsWith("<new_messages>")
                .contains("owner (human): [media: photo]")
                .contains("[time gap: 6m]")
                .doesNotContain("[owner phone reply]");

        LlmContentPart.ToolUsePart secondWarmCall = (LlmContentPart.ToolUsePart) warm.get(4).parts().getFirst();
        assertThat(secondWarmCall.id()).startsWith("hist_warm_3_1_");
        assertThat(((LlmContentPart.ToolResultPart) warm.get(5).parts().getFirst()).content())
                .isEqualTo("{\"status\":\"sent\",\"origin\":\"owner (human)\",\"msg_ids\":[8]}");

        assertThat(((LlmContentPart.ToolUsePart) warm.get(7).parts().getFirst()).name()).isEqualTo("send_reaction");
        assertThat(((LlmContentPart.ToolResultPart) warm.get(8).parts().getFirst()).content())
                .isEqualTo("{\"status\":\"sent\",\"origin\":\"owner (human)\"}");

        // Warm burst starting directly with manual owner reply must NOT inject [session start].
        List<LlmMessage> directOwnerWarm = assembler.renderWarmHistory(
                List.of(msg(20L, true, "human", "btw running 5m late", t0 + 500L)),
                new LinkedHashMap<>(),
                t0 + 490L,
                ZoneOffset.UTC,
                Map.of(),
                Set.of(),
                Map.of(),
                List.of("send_message"),
                Set.of(),
                Integer.MAX_VALUE,
                4);
        assertThat(directOwnerWarm).hasSize(2);
        assertThat(directOwnerWarm.get(0).role()).isEqualTo(LlmMessage.Role.ASSISTANT);
        assertThat(directOwnerWarm.get(1).role()).isEqualTo(LlmMessage.Role.TOOL_RESULT);
    }

    @Test
    void buildBlock2RendersTemporaryAutonomyCueRecentlyCompletedDirectivesAndTailWatchGuidance() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));

        Directive tempActive = new Directive(
                "dir-temp", "m-1", 101L, "Kathy", "Confirm arrival window", "Kathy confirms ETA",
                false, "active", null, null, null, false, true, NOW.plusSeconds(1800), NOW, NOW, null);
        Directive completedWithOutcome = new Directive(
                "dir-done", "m-0", 101L, "Kathy", "Cancel 7pm dinner", "Kathy acknowledges",
                true, "confirmed", "Kathy said ok, no worries", 44L, "ok", false, true,
                NOW.plusSeconds(600), NOW.minusSeconds(3600), NOW.minusSeconds(1200), NOW.minusSeconds(1200));
        Directive completedBlankOutcome = new Directive(
                "dir-blank", "m-0", 101L, "Kathy", "Send address", "Address sent",
                true, "tentative", "  ", null, null, false, false,
                null, NOW.minusSeconds(7200), NOW.minusSeconds(2400), NOW.minusSeconds(2400));

        PromptAssembler.AssembledBlock assembled = assembler.buildBlock2ResolvedWithSpans(
                101L,
                "Kathy",
                "kathy",
                policy,
                null,
                null,
                false,
                null,
                List.of(tempActive),
                List.of(completedWithOutcome, completedBlankOutcome),
                true,
                null,
                List.of("read_chat", "escalate_to_owner", "noop"));

        assertThat(assembled.text())
                .contains("- [dir-temp] [TEMPORARY AUTONOMY] Confirm arrival window | definition_of_done: Kathy confirms ETA | TEMPORARY AUTONOMY: keep autonomous replies strictly scoped to this directive and avoid starting unrelated autonomous threads.")
                .contains("## Recently Completed Owner Directives (Context Only — Already Completed, Do Not Re-Execute)")
                .contains("- [dir-done] (resolved " + NOW.minusSeconds(1200) + ", status=confirmed): Cancel 7pm dinner | outcome: Kathy said ok, no worries")
                .contains("- [dir-blank] (resolved " + NOW.minusSeconds(2400) + ", status=tentative): Send address | outcome: none")
                .contains("## [POST-MISSION ESCALATION WATCH]")
                .contains("Call `noop` on benign acknowledgments")
                .contains("Mode 1 silent `escalate_to_owner` (omit `soft_stall_bubbles`)");
        assertThat(assembled.spans())
                .anySatisfy(s -> assertThat(s.sourceId()).isEqualTo("runtime:directives"));

        // Non-tail-watch omits [POST-MISSION ESCALATION WATCH] while still rendering recently completed directives.
        PromptAssembler.AssembledBlock nonWatch = assembler.buildBlock2ResolvedWithSpans(
                101L,
                "Kathy",
                "kathy",
                policy,
                null,
                null,
                false,
                null,
                List.of(),
                List.of(completedWithOutcome),
                false,
                null,
                List.of("read_chat", "send_message"));
        assertThat(nonWatch.text())
                .contains("## Recently Completed Owner Directives (Context Only — Already Completed, Do Not Re-Execute)")
                .doesNotContain("[POST-MISSION ESCALATION WATCH]");
    }

    @Test
    void renderColdStartHistoryWithinBudgetTrimsOlderHistoryWhilePreservingActiveTurn() {
        long t0 = 1_764_320_000L;
        String padding = "alpha beta gamma delta epsilon zeta eta theta ".repeat(6);
        List<MessageRecord> messages = List.of(
                new MessageRecord(101L, 1L, 2L, false, "peer", "old-1 " + padding, null, null, null, t0, null, null, List.of(), t0),
                new MessageRecord(101L, 2L, 1L, true, "human", "old-2 " + padding, null, null, null, t0 + 10, null, null, List.of(), t0 + 10),
                new MessageRecord(101L, 3L, 2L, false, "peer", "mid-3 " + padding, null, null, null, t0 + 20, null, null, List.of(), t0 + 20),
                new MessageRecord(101L, 4L, 2L, false, "peer", "active-4 " + padding, null, null, null, t0 + 30, null, null, List.of(), t0 + 30),
                new MessageRecord(101L, 5L, 2L, false, "peer", "active-5 " + padding, null, null, null, t0 + 40, null, null, List.of(), t0 + 40));

        // 1. Empty input returns empty window.
        PromptAssembler.ColdStartHistoryWindow empty = assembler.renderColdStartHistoryWithinBudget(
                List.of(), Set.of(), 100, ZoneOffset.UTC, Map.of(), Set.of(), Map.of(), List.of("send_message"), Set.of(), 0);
        assertThat(empty.keptMessages()).isEmpty();
        assertThat(empty.history()).isEmpty();
        assertThat(empty.windowStartMsgId()).isNull();
        assertThat(empty.estimatedTokens()).isZero();

        // 2. Tight budget trims older messages (1..3) but preserves active messages (4..5) even if over budget.
        PromptAssembler.ColdStartHistoryWindow tight = assembler.renderColdStartHistoryWithinBudget(
                messages, Set.of(4L, 5L), 10, ZoneOffset.UTC, Map.of(), Set.of(), Map.of(), List.of("send_message"), Set.of(), 0);
        assertThat(tight.keptMessages()).extracting(MessageRecord::msgId).containsExactly(4L, 5L);
        assertThat(tight.windowStartMsgId()).isEqualTo(4L);
        assertThat(tight.snapshots().keySet()).containsExactly(4L, 5L);
        assertThat(tight.estimatedTokens()).isEqualTo(CacheSession.estimateMessages(tight.history()));

        // 3. Intermediate budget keeps the longest fitting suffix ending at msg 5 (e.g. msgs 3..5).
        PromptAssembler.ColdStartHistoryWindow threeMsgs = assembler.renderColdStartHistoryWithinBudget(
                messages.subList(2, 5), Set.of(4L, 5L), 100_000, ZoneOffset.UTC, Map.of(), Set.of(), Map.of(), List.of("send_message"), Set.of(), 0);
        PromptAssembler.ColdStartHistoryWindow exactFit = assembler.renderColdStartHistoryWithinBudget(
                messages, Set.of(4L, 5L), threeMsgs.estimatedTokens(), ZoneOffset.UTC, Map.of(), Set.of(), Map.of(), List.of("send_message"), Set.of(), 0);
        assertThat(exactFit.keptMessages()).extracting(MessageRecord::msgId).containsExactly(3L, 4L, 5L);
        assertThat(exactFit.windowStartMsgId()).isEqualTo(3L);

        // 4. assembleRequestMessages sets cacheBreakpoint on trailing Block 3 message only and appends Block 4.
        List<LlmMessage> reqMsgs = PromptAssembler.assembleRequestMessages(
                List.of(LlmMessage.userText("b3-first"), LlmMessage.userText("b3-last")), "<turn_state/>");
        assertThat(reqMsgs).hasSize(3);
        assertThat(reqMsgs.get(0).cacheBreakpoint()).isFalse();
        assertThat(reqMsgs.get(1).cacheBreakpoint()).isTrue();
        assertThat(reqMsgs.get(2).cacheBreakpoint()).isFalse();

        // 5. ResolvedPragmaticsProfile.extractGroundedStickerIds trims, deduplicates, preserves order,
        // ignores blanks/null, and returns an unmodifiable set.
        assertThat(ResolvedPragmaticsProfile.extractGroundedStickerIds(null)).isEmpty();
        ResolvedPragmaticsProfile blankOnly = new ResolvedPragmaticsProfile(
                List.of(new ResolvedPragmaticsProfile.ResolvedSticker("   ", "p", "😊", false, 1, null, null, null)),
                List.of(),
                List.of(),
                false,
                null);
        assertThat(ResolvedPragmaticsProfile.extractGroundedStickerIds(blankOnly)).isEmpty();
        ResolvedPragmaticsProfile pragmatics = new ResolvedPragmaticsProfile(
                List.of(
                        new ResolvedPragmaticsProfile.ResolvedSticker(" stk_1 ", "p", "😊", false, 3, null, null, null),
                        new ResolvedPragmaticsProfile.ResolvedSticker("   ", "p", "😊", false, 1, null, null, null),
                        new ResolvedPragmaticsProfile.ResolvedSticker("stk_1", "p", "😊", false, 2, null, null, null),
                        new ResolvedPragmaticsProfile.ResolvedSticker("stk_2", "p", "🔥", false, 1, null, null, null),
                        new ResolvedPragmaticsProfile.ResolvedSticker("stk_3", "p", "👍", false, 1, null, null, null)),
                List.of(),
                List.of(),
                false,
                null);
        Set<String> groundedIds = ResolvedPragmaticsProfile.extractGroundedStickerIds(pragmatics);
        assertThat(groundedIds).containsExactly("stk_1", "stk_2", "stk_3");
        assertThatThrownBy(() -> groundedIds.add("stk_4"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
