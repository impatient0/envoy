package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
                true);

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
                false);

        assertThat(inactiveBlock4)
                .contains("unread_count: 1")
                .doesNotContain("recently_in_chat");
    }

    @Test
    void backwardCompatibleBlock4OverloadsOmitRecentlyInChat() {
        String fiveArg = assembler.buildBlock4VolatileSuffix(NOW, ZoneOffset.UTC, 0, null, List.of());
        String sevenArg = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 2, null, List.of(), "scheduled_wake", "{\"k\":1}");
        String eightArg = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 2, null, List.of(), null, null, List.of());

        assertThat(fiveArg).doesNotContain("recently_in_chat").doesNotContain("active_outbound_job");
        assertThat(sevenArg).doesNotContain("recently_in_chat").doesNotContain("active_outbound_job");
        assertThat(eightArg).doesNotContain("recently_in_chat").doesNotContain("active_outbound_job");
        String nineArg = assembler.buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 2, null, List.of(), null, null, List.of(), true);
        assertThat(nineArg).contains("recently_in_chat: true").doesNotContain("active_outbound_job");
    }

    @Test
    void buildBlock4VolatileSuffixSurfacesActiveOutboundJobWhenPresent() {
        OutboundJobRecord inProgress = new OutboundJobRecord(
                "job_abc",
                101L,
                "send_message",
                List.of(new OutboundBubble("first bubble", 399L), new OutboundBubble("second bubble")),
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
                NOW, ZoneOffset.UTC, 1, null, List.of(), null, null, List.of(), true, inProgress);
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
                List.of(new OutboundBubble("omw")),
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
                NOW, ZoneOffset.UTC, 1, null, List.of(), null, null, List.of(), false, queuedNoSentIds);
        assertThat(block4Queued)
                .contains("  job_id: job_q")
                .contains("  status: queued")
                .doesNotContain("sent_msg_ids:");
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
                .contains("Set `reply_to_msg_id`")
                .contains("Omit `reply_to_msg_id`")
                .contains("very last message")
                .contains("latest peer burst as a single unit")
                .doesNotContain("quote-replying is fine")
                .contains("active_outbound_job")
                .contains("## Owner's Writing Style in This Chat (Imitate This Voice)")
                .contains("<conversation_history>")
                .contains("envoy (proxy)")
                .contains("reciprocate banter")
                .contains("not sure yet...")
                .contains("driving agent")
                .contains("third person")
                .contains("send_sticker")
                .contains("Sticker library:")
                .contains("never invent, guess, or modify sticker IDs")
                .doesNotContainIgnoringCase("hermes");

        String toolsYaml = Files.readString(Path.of("src/main/resources/tools/dialog-tools.yaml"));
        assertThat(toolsYaml)
                .contains("active_outbound_job")
                .contains("interleaved threads")
                .contains("earlier peer message with at least one message after it")
                .contains("Omit reply_to_msg_id")
                .contains("very last message")
                .contains("latest peer burst as a single unit")
                .doesNotContain("You MUST set reply_to_msg_id")
                .doesNotContain("NEVER set reply_to_msg_id")
                .doesNotContain("typing_delay_sec");
    }

    @Test
    void buildBlock2SurfacesOneShotMarkerOnlyForOneShotDirectives() {
        ResolvedPolicy policy = new PolicyResolver(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        Directive oneShot = new Directive(
                "dir-os", null, 101L, "Alice", "Tell Alice 5pm", "Send update", true,
                "active", null, null, null, false, null, NOW, NOW, null);
        Directive normal = new Directive(
                "dir-rw", null, 101L, "Alice", "Ask Alice about Friday", "Alice confirms", false,
                "active", null, null, null, false, null, NOW, NOW, null);

        String block2 = assembler.buildBlock2(101L, "Alice", "alice", policy, null, null, List.of(oneShot, normal));
        assertThat(block2)
                .contains("- [dir-os] [ONE-SHOT] Tell Alice 5pm | definition_of_done: Send update")
                .contains("- [dir-rw] Ask Alice about Friday | definition_of_done: Alice confirms")
                .doesNotContain("[dir-rw] [ONE-SHOT]");
    }

    @Test
    void buildBlock2FramesOwnerStyleAndContactMemoryAndOmitsUnactionableStickerHabits() {
        ResolvedPolicy policy = new PolicyResolver(new PolicyLoader().load(Path.of("config/policies.yaml")))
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
                                        new StyleCandidateMessage(100L, "peer", 1_764_320_000L, "yo free tonight?", null, null, null, List.of()),
                                        new StyleCandidateMessage(101L, "owner", 1_764_320_010L, "yeah", null, null, null, List.of()),
                                        new StyleCandidateMessage(102L, "owner", 1_764_320_012L, "around 8?", null, null, null, List.of(new MessageReaction("🔥", 1, false))))),
                        new StyleCandidateSnippet(
                                "s2",
                                "owner_initiated",
                                List.of(
                                        new StyleCandidateMessage(201L, "owner", 1_764_321_000L, "btw check this out", null, null, null, List.of()))),
                        new StyleCandidateSnippet(
                                "s3",
                                "quote_reply",
                                List.of(
                                        new StyleCandidateMessage(301L, "peer", 1_764_322_000L, "still good for friday?", null, null, null, List.of()),
                                        new StyleCandidateMessage(303L, "owner", 1_764_322_015L, "100%", 301L, null, null, List.of())))));
        ContactMemorySnapshot memory = new ContactMemorySnapshot("Lives in Berlin.", "Close college friend.");

        String withoutStickerTool = assembler.buildBlock2(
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
                .contains("Observed baseline (18 authentic owner turns): 2.15 bubbles/turn, median 19 chars/bubble, 85% lowercase, 5% trailing periods, 10% emoji rate, 20% reaction rate.")
                .doesNotContain("stickers")
                .contains("[multi_bubble_reply]")
                .contains("[#100] peer: yo free tonight?")
                .contains("[#102] owner (human): around 8? [reactions: 🔥]")
                .contains("[owner_opener]\n- [Owner initiated]\n  [#201] owner (human): btw check this out")
                .contains("[quote_reply]")
                .contains("[#303] owner (human): (reply to #301) 100%")
                .doesNotContain("- Peer: \"\"");

        String withStickerTool = assembler.buildBlock2(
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

        String nullDisplayName = assembler.buildBlock2(
                101L,
                null,
                null,
                policy,
                styleProfile,
                memory,
                List.of());
        assertThat(nullDisplayName)
                .contains("## About This Contact (Contact Memory Snapshot)")
                .doesNotContain("stickers");
    }

    @Test
    void renderHistoryChunkUsesOwnerHumanAndEnvoyProxyLabels() {
        Map<Long, CacheSession.MessageSnapshot> snapshots = new LinkedHashMap<>();
        List<MessageRecord> initialMessages = List.of(
                msg(1L, false, "peer", "hey", 1_764_320_000L),
                msg(2L, true, "human", "yo", 1_764_320_010L),
                msg(3L, true, "daemon", "omw", 1_764_320_020L));

        String initialChunk = assembler.renderHistoryChunk(
                initialMessages, snapshots, null, ZoneOffset.UTC, true);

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

        String deltaChunk = assembler.renderHistoryChunk(
                incrementalMessages, snapshots, 1_764_320_020L, ZoneOffset.UTC, false);

        assertThat(deltaChunk)
                .contains("<new_messages>")
                .contains("[owner phone reply] owner (human): actually 8pm")
                .contains("peer: sounds good")
                .contains("envoy (proxy): bet")
                .doesNotContain("[manual owner phone reply]")
                .doesNotContain("envoy (you):");
    }

    private static MessageRecord msg(long msgId, boolean isOutgoing, String origin, String text, long timestamp) {
        return new MessageRecord(
                101L, msgId, isOutgoing ? 1L : 2L, isOutgoing, origin, text,
                null, null, null, timestamp, null, null, List.of(), timestamp);
    }

    @Test
    void buildBlock2ResolvedRendersCuratedNotesAndGroupedVerbatimExcerpts() {
        ResolvedPolicy policy = new PolicyResolver(new PolicyLoader().load(Path.of("config/policies.yaml")))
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
                                        new StyleCandidateMessage(201L, "peer", 1_764_320_000L, "you free?", null, null, null, List.of()),
                                        new StyleCandidateMessage(202L, "owner", 1_764_320_010L, "Impossiburu", 201L, null, null, List.of(new MessageReaction("👍", 1, false))))),
                        new CuratedStyleExcerpt(
                                "s1",
                                "owner_opener",
                                "casual opener",
                                List.of(
                                        new StyleCandidateMessage(105L, "owner", 1_764_310_000L, "yo", null, null, null, List.of()),
                                        new StyleCandidateMessage(106L, "owner", 1_764_310_002L, "coffee?", null, null, null, List.of())))),
                List.of("😂"),
                List.of("👍"));
        ResolvedStyleProfile resolved = ResolvedStyleProfile.fromCurated(
                42,
                new StyleMetrics(2.33, 24, 0.12, 0.04, 0.03, 0.06, 0.08),
                curated);

        String withoutStickerOrReaction = assembler.buildBlock2Resolved(
                101L, "Alice", "alice", policy, resolved, null, List.of(), List.of("read_chat", "send_message"));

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
                .contains("[owner_opener]\n- [Owner initiated]\n  [#105] owner (human): yo\n  [#106] owner (human): coffee?")
                .contains("[quote_reply]\n- Exchange:\n  [#201] peer: you free?\n  [#202] owner (human): (reply to #201) Impossiburu [reactions: 👍]");

        String withReactionOnly = assembler.buildBlock2Resolved(
                101L, "Alice", "alice", policy, resolved, null, List.of(), List.of("read_chat", "send_message", "send_reaction"));
        assertThat(withReactionOnly)
                .contains("Observed baseline (42 authentic owner turns): 2.33 bubbles/turn, median 24 chars/bubble, 12% lowercase, 4% trailing periods, 3% emoji rate, 8% reaction rate.")
                .contains("Top reactions: 👍")
                .doesNotContain("stickers")
                .doesNotContain("Uses stickers sparingly");

        String withStickerAndReaction = assembler.buildBlock2Resolved(
                101L, "Alice", "alice", policy, resolved, null, List.of(), List.of("read_chat", "send_sticker", "send_reaction"));
        assertThat(withStickerAndReaction)
                .contains("6% stickers, 8% reaction rate.")
                .contains("- The owner: Uses stickers sparingly when teasing");
    }

    @Test
    void buildBlock2GatesCapabilityNotesWithWordBoundaryGuards() {
        ResolvedPolicy policy = new PolicyResolver(new PolicyLoader().load(Path.of("config/policies.yaml")))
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
                        List.of(new StyleCandidateMessage(105L, "owner", 1_764_310_000L, "yo", null, null, null, List.of())))),
                List.of("😂"),
                List.of("👍", "🔥"));
        ResolvedStyleProfile resolved = ResolvedStyleProfile.fromCurated(
                20,
                new StyleMetrics(1.5, 12, 0.5, 0.1, 0.2, 0.1, 0.25),
                curated);

        String messageOnly = assembler.buildBlock2Resolved(
                101L, "Alice", "alice", policy, resolved, null, List.of(), List.of("send_message"));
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
                101L, "Alice", "alice", policy, resolved, null, List.of(), List.of("send_message", "send_reaction"));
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
        ResolvedPolicy policy = new PolicyResolver(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        CuratedStyleProfile curatedStyle = new CuratedStyleProfile(
                List.of("Keeps banter punchy"),
                List.of(new CuratedStyleExcerpt(
                        "s1",
                        "owner_opener",
                        null,
                        List.of(new StyleCandidateMessage(105L, "owner", 1_764_310_000L, "yo", null, null, null, List.of())))),
                List.of("✨", "💀"),
                List.of("👍"));
        ResolvedStyleProfile resolvedStyle = ResolvedStyleProfile.fromCurated(
                30,
                new StyleMetrics(2.0, 20, 0.5, 0.1, 0.15, 0.1, 0.2),
                curatedStyle);

        ResolvedPragmaticsProfile pragmatics = new ResolvedPragmaticsProfile(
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
                List.of(new CuratedEmojiEntry("✨", 9, "Ironic deadpan sarcasm on bad news")));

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
                null,
                List.of("read_chat", "send_message", "send_sticker"));

        assertThat(withStickerTool.text())
                .doesNotContain("Top emojis:")
                .contains("Emoji pragmatics:\n- ✨: Ironic deadpan sarcasm on bad news")
                .contains("Sticker library:\n"
                        + "- AgAD_cat_1 (💀, pack: cat_memes): Wide-eyed gray cat staring blankly — use when: Reacting to cursed deploy news\n"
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

        String chunk = assembler.renderHistoryChunk(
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
        ResolvedPolicy policy = new PolicyResolver(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        CuratedStyleProfile curatedStyle = new CuratedStyleProfile(
                List.of("Reacts quickly with fire or thumbs up"),
                List.of(
                        new CuratedStyleExcerpt(
                                "s_concise",
                                "concise_or_reaction",
                                null,
                                List.of(
                                        new StyleCandidateMessage(100L, "peer", 1_764_310_000L, "bet", null, null, null, List.of()),
                                        new StyleCandidateMessage(101L, "owner", 1_764_310_005L, "bet", null, null, null, List.of()))),
                        new CuratedStyleExcerpt(
                                "s_reaction",
                                "reaction",
                                null,
                                List.of(
                                        new StyleCandidateMessage(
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
                                        new StyleCandidateMessage(103L, "peer", 1_764_310_020L, "where?", null, null, null, List.of()),
                                        new StyleCandidateMessage(104L, "owner", 1_764_310_025L, "downtown", 103L, null, null, List.of())))),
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
                List.of(new CuratedEmojiEntry("✨", 9, "Ironic hype")),
                List.of(new CuratedReactionEntry("🔥", 6, "Genuine hype on good news or plans")),
                true);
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
                null,
                List.of("read_chat", "send_message", "send_reaction"));
        assertThat(rendered.text())
                .doesNotContain("Top reactions:")
                .contains("Reaction pragmatics:\n- 🔥: Genuine hype on good news or plans")
                .contains("- Exchange:\n  [#102] peer: booked the ramen place [reactions: 🔥]");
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
                List.of(new CuratedEmojiEntry("✨", 9, "Ironic hype")),
                List.of(),
                false);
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
                List.of(), List.of(), List.of(), true);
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
}
