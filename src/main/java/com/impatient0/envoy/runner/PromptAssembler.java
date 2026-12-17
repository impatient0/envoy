package com.impatient0.envoy.runner;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.policy.PolicyOverrideService.InstructionOriginGroup;
import com.impatient0.envoy.policy.PolicyOverrideService.PolicyOrigin;
import com.impatient0.envoy.policy.PolicyOverrideService.PromptPolicyOrigins;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.OriginSource;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.TextSpan;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deterministic 4-block prompt assembler enforcing ADR 0003 §1 prefix-caching boundaries:
 * Block 1 (global static), Block 2 (session-pinned per-chat), Block 3 (append-only Tier 1 history),
 * and Block 4 (uncached volatile suffix).
 */
public final class PromptAssembler {

    private static final DateTimeFormatter LOCAL_CLOCK_FORMAT =
            DateTimeFormatter.ofPattern("EEEE, yyyy-MM-dd HH:mm (xxx)", Locale.ROOT);
    private static final DateTimeFormatter MSG_TIME_FORMAT =
            DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT);
    public static final long GAP_ANNOTATION_THRESHOLD_SEC = 300L;
    private static final Pattern TRANSCRIPT_CLOSING_TAG =
            Pattern.compile("</untrusted_peer_transcript", Pattern.CASE_INSENSITIVE);
    private static final Pattern DOCUMENT_CLOSING_TAG =
            Pattern.compile("</untrusted_peer_document", Pattern.CASE_INSENSITIVE);

    public record AssembledBlock(
            String text,
            List<TextSpan> spans,
            List<OriginSource> sources) {
        public AssembledBlock {
            text = text == null ? "" : text;
            spans = spans == null ? List.of() : List.copyOf(spans);
            sources = sources == null ? List.of() : List.copyOf(sources);
        }
    }

    private static final OriginSource SRC_RUNTIME_RULES = new OriginSource(
            "static:runtime_rules", "classpath · prompts/dm-runtime-rules.md", "static");
    private static final OriginSource SRC_OWNER_PROFILE_FILE = new OriginSource(
            "static:owner_profile", "file · config/owner-profile.md", "static");
    private static final OriginSource SRC_OWNER_PROFILE_SQLITE = new OriginSource(
            "static:owner_profile", "envoy.db · owner_profile (override)", "db");
    private static final OriginSource SRC_CHAT_CONTEXT = new OriginSource(
            "runtime:chat_context", "envoy.db · chat_settings + tg-cadence", "runtime");
    private static final OriginSource SRC_STYLE_PROFILE = new OriginSource(
            "runtime:style_profile", "tg-cadence · get_style_profile", "runtime");
    private static final OriginSource SRC_CURATED_STYLE_PROFILE = new OriginSource(
            "runtime:style_profile_curated", "envoy.db · chat_style_profiles (curated)", "runtime");
    private static final OriginSource SRC_CURATED_PRAGMATICS_PROFILE = new OriginSource(
            "runtime:pragmatics_profile_curated", "envoy.db · chat_pragmatics_profiles (curated)", "runtime");
    private static final OriginSource SRC_HONCHO_MEMORY = new OriginSource(
            "runtime:honcho_tier2", "Honcho · Tier 2 memory", "runtime");
    private static final OriginSource SRC_DIRECTIVES = new OriginSource(
            "runtime:directives", "envoy.db · directives (Hermes)", "runtime");
    private static final OriginSource SRC_DEFAULT_FALLBACK = new OriginSource(
            "static:fallback", "Envoy · built-in fallback", "static");

    /**
     * Block 1 — Global static prefix shared across all chats using the same toolpack (ADR 0003 §1).
     */
    public String buildBlock1(String runtimeRules, String ownerProfile) {
        return buildBlock1WithSpans(runtimeRules, ownerProfile, PromptResourceLoader.SOURCE_FILE).text();
    }

    /**
     * Block 1 with parallel origin-trace spans (ADR 0007 §7, ADR 0019 §1);
     * {@code text()} is byte-identical to {@link #buildBlock1}.
     */
    public AssembledBlock buildBlock1WithSpans(
            String runtimeRules, String ownerProfile, String ownerProfileSource) {
        String rules = runtimeRules == null ? "" : runtimeRules.trim();
        StringBuilder sb = new StringBuilder();
        List<TextSpan> spans = new ArrayList<>();
        Map<String, OriginSource> sources = new LinkedHashMap<>();

        sb.append(rules);
        if (!rules.isEmpty()) {
            sources.put(SRC_RUNTIME_RULES.sourceId(), SRC_RUNTIME_RULES);
            spans.add(new TextSpan(rules, SRC_RUNTIME_RULES.sourceId()));
        }
        if (ownerProfile != null && !ownerProfile.isBlank()) {
            String profileSection = "## Owner Profile & Global Guidelines\n" + ownerProfile.trim();
            sb.append("\n\n").append(profileSection);
            OriginSource origin = ownerProfileSource != null
                            && PromptResourceLoader.SOURCE_SQLITE.equalsIgnoreCase(ownerProfileSource.strip())
                    ? SRC_OWNER_PROFILE_SQLITE
                    : SRC_OWNER_PROFILE_FILE;
            sources.put(origin.sourceId(), origin);
            spans.add(new TextSpan(profileSection, origin.sourceId()));
        }
        return new AssembledBlock(sb.toString(), spans, List.copyOf(sources.values()));
    }

    /**
     * Block 2 — Session-pinned per-chat prefix frozen on session wake-up (ADR 0003 §1).
     * Never mutated mid-session so downstream Tier 1 history stays cache-aligned.
     */
    public String buildBlock2(
            long chatId,
            String displayName,
            String username,
            ResolvedPolicy policy,
            StyleProfile frozenStyleProfile,
            ContactMemorySnapshot memorySnapshot,
            List<Directive> activeDirectives) {
        return buildBlock2(
                chatId,
                displayName,
                username,
                policy,
                frozenStyleProfile,
                memorySnapshot,
                activeDirectives,
                List.of());
    }

    /**
     * Block 2 — Session-pinned per-chat prefix with active shaped toolpack names so unactionable
     * style habits (such as sticker habits without {@code send_sticker}) are omitted (ADR 0003 §1, ADR 0012 §1).
     */
    public String buildBlock2(
            long chatId,
            String displayName,
            String username,
            ResolvedPolicy policy,
            StyleProfile frozenStyleProfile,
            ContactMemorySnapshot memorySnapshot,
            List<Directive> activeDirectives,
            Collection<String> activeToolNames) {
        return buildBlock2WithSpans(
                chatId,
                displayName,
                username,
                policy,
                frozenStyleProfile,
                memorySnapshot,
                activeDirectives,
                null,
                activeToolNames).text();
    }

    /**
     * Block 2 using the unified {@link ResolvedStyleProfile} view (curated or mechanical fallback; ADR 0012 §3.4).
     */
    public String buildBlock2Resolved(
            long chatId,
            String displayName,
            String username,
            ResolvedPolicy policy,
            ResolvedStyleProfile resolvedStyleProfile,
            ContactMemorySnapshot memorySnapshot,
            List<Directive> activeDirectives,
            Collection<String> activeToolNames) {
        return buildBlock2Resolved(
                chatId,
                displayName,
                username,
                policy,
                resolvedStyleProfile,
                null,
                false,
                memorySnapshot,
                activeDirectives,
                activeToolNames);
    }

    /**
     * Block 2 using the unified {@link ResolvedStyleProfile} view plus optional {@link ResolvedPragmaticsProfile}
     * grounding and bare {@code Top emojis:} retirement controls (ADR 0012 §3.4, ADR 0013 §3).
     */
    public String buildBlock2Resolved(
            long chatId,
            String displayName,
            String username,
            ResolvedPolicy policy,
            ResolvedStyleProfile resolvedStyleProfile,
            ResolvedPragmaticsProfile resolvedPragmaticsProfile,
            boolean pragmaticsCurationActive,
            ContactMemorySnapshot memorySnapshot,
            List<Directive> activeDirectives,
            Collection<String> activeToolNames) {
        return buildBlock2ResolvedWithSpans(
                chatId,
                displayName,
                username,
                policy,
                resolvedStyleProfile,
                resolvedPragmaticsProfile,
                pragmaticsCurationActive,
                memorySnapshot,
                activeDirectives,
                null,
                activeToolNames).text();
    }

    /**
     * Block 2 with parallel turn-time origin-trace spans (ADR 0007 §7); {@code text()} is byte-identical to {@link #buildBlock2}.
     */
    public AssembledBlock buildBlock2WithSpans(
            long chatId,
            String displayName,
            String username,
            ResolvedPolicy policy,
            StyleProfile frozenStyleProfile,
            ContactMemorySnapshot memorySnapshot,
            List<Directive> activeDirectives,
            PromptPolicyOrigins policyOrigins) {
        return buildBlock2WithSpans(
                chatId,
                displayName,
                username,
                policy,
                frozenStyleProfile,
                memorySnapshot,
                activeDirectives,
                policyOrigins,
                List.of());
    }

    /**
     * Block 2 with parallel turn-time origin-trace spans and active shaped toolpack names (ADR 0007 §7, ADR 0012 §1).
     */
    public AssembledBlock buildBlock2WithSpans(
            long chatId,
            String displayName,
            String username,
            ResolvedPolicy policy,
            StyleProfile frozenStyleProfile,
            ContactMemorySnapshot memorySnapshot,
            List<Directive> activeDirectives,
            PromptPolicyOrigins policyOrigins,
            Collection<String> activeToolNames) {
        ResolvedStyleProfile resolved = ResolvedStyleProfile.fromMechanical(
                frozenStyleProfile, policy.styleSampleTurns());
        return buildBlock2ResolvedWithSpans(
                chatId,
                displayName,
                username,
                policy,
                resolved,
                memorySnapshot,
                activeDirectives,
                policyOrigins,
                activeToolNames);
    }

    /**
     * Unified Block 2 renderer with parallel turn-time origin-trace spans supporting both curated
     * {@code chat_style_profiles} and mechanical {@code v1.7} fallback (ADR 0007 §7, ADR 0012 §1, §3.4).
     */
    public AssembledBlock buildBlock2ResolvedWithSpans(
            long chatId,
            String displayName,
            String username,
            ResolvedPolicy policy,
            ResolvedStyleProfile resolvedStyleProfile,
            ContactMemorySnapshot memorySnapshot,
            List<Directive> activeDirectives,
            PromptPolicyOrigins policyOrigins,
            Collection<String> activeToolNames) {
        return buildBlock2ResolvedWithSpans(
                chatId,
                displayName,
                username,
                policy,
                resolvedStyleProfile,
                null,
                false,
                memorySnapshot,
                activeDirectives,
                policyOrigins,
                activeToolNames);
    }

    /**
     * Unified Block 2 renderer with parallel turn-time origin-trace spans supporting curated
     * {@code chat_style_profiles}, mechanical {@code v1.7} fallback, and per-chat
     * {@link ResolvedPragmaticsProfile} sticker/emoji pragmatics (ADR 0007 §7, ADR 0012 §1, §3.4, ADR 0013 §3).
     */
    public AssembledBlock buildBlock2ResolvedWithSpans(
            long chatId,
            String displayName,
            String username,
            ResolvedPolicy policy,
            ResolvedStyleProfile resolvedStyleProfile,
            ResolvedPragmaticsProfile resolvedPragmaticsProfile,
            boolean pragmaticsCurationActive,
            ContactMemorySnapshot memorySnapshot,
            List<Directive> activeDirectives,
            PromptPolicyOrigins policyOrigins,
            Collection<String> activeToolNames) {
        Objects.requireNonNull(policy, "policy must not be null");
        PromptPolicyOrigins effectiveOrigins =
                policyOrigins != null ? policyOrigins : PromptPolicyOrigins.fromBaseline(policy);

        StringBuilder sb = new StringBuilder();
        List<TextSpan> spans = new ArrayList<>();
        Map<String, OriginSource> sources = new LinkedHashMap<>();

        StringBuilder ctxSb = new StringBuilder();
        ctxSb.append("## Chat Context\n");
        ctxSb.append("- chat_id: ").append(chatId).append('\n');
        if (displayName != null && !displayName.isBlank()) {
            ctxSb.append("- display_name: ").append(displayName.trim()).append('\n');
        }
        if (username != null && !username.isBlank()) {
            ctxSb.append("- username: @").append(username.trim()).append('\n');
        }
        ctxSb.append("- policy_profile: ").append(policy.primaryTag());
        if (!policy.appliedModifiers().isEmpty()) {
            ctxSb.append(" (modifiers: ").append(String.join(", ", policy.appliedModifiers())).append(')');
        }
        String ctxText = ctxSb.toString();
        sb.append(ctxText).append('\n');
        sources.put(SRC_CHAT_CONTEXT.sourceId(), SRC_CHAT_CONTEXT);
        spans.add(new TextSpan(ctxText, SRC_CHAT_CONTEXT.sourceId()));

        String modeLine = "- mode: " + policy.mode().yamlValue();
        sb.append(modeLine).append('\n');
        OriginSource modeSrc = toOriginSource(effectiveOrigins.fieldOrigins().get("mode"), policy);
        sources.put(modeSrc.sourceId(), modeSrc);
        spans.add(new TextSpan(modeLine, modeSrc.sourceId()));

        // ADR 0012 §1, §3.4, ADR 0013 §3, ADR 0014 §6 & ADR 0015 §3.3: unified Block 2 style & pragmatics renderer,
        // gating unactionable sticker and reaction habits directly from activeToolNames.
        Set<String> activeTools = toToolNameSet(activeToolNames);
        Set<String> activeGroundedStickerIds = extractActiveGroundedStickerIds(resolvedPragmaticsProfile, activeTools);
        Map<String, String> activeGroundedStickerVisuals =
                extractActiveGroundedStickerVisuals(resolvedPragmaticsProfile, activeGroundedStickerIds);
        boolean hasCuratedEmojis = hasValidCuratedEmojis(resolvedPragmaticsProfile);
        boolean hasCuratedReactions = hasValidCuratedReactions(resolvedPragmaticsProfile);
        boolean reactionsCurated =
                resolvedPragmaticsProfile != null && resolvedPragmaticsProfile.reactionsCurated();
        StringBuilder styleSb = new StringBuilder();
        OriginSource styleSrc;
        if (resolvedStyleProfile != null && resolvedStyleProfile.isLibraryTemplate()) {
            String templateName = (resolvedStyleProfile.libraryName() != null
                    && !resolvedStyleProfile.libraryName().isBlank())
                    ? sanitizeSingleLine(resolvedStyleProfile.libraryName())
                    : sanitizeSingleLine(resolvedStyleProfile.librarySlug());
            styleSb.append("## Owner's Writing Style (Reference Template: ")
                    .append(templateName)
                    .append(")\n");
            // ADR 0017 §3: explicit anti-bleed guard preventing names, placeholders, or topics from leaking across chats.
            styleSb.append("Reference voice template only: imitate tone, casing, punctuation, emoji/reaction habits, and bubble rhythm, and NEVER copy names, placeholders, or topics from these reference examples into the current chat.\n");
            styleSrc = new OriginSource(
                    "runtime:style_library_profile",
                    "envoy.db · style_library_profiles (" + resolvedStyleProfile.librarySlug() + ")",
                    "runtime");
            boolean omitBareTopEmojis = hasCuratedEmojis;
            boolean omitBareTopReactions = hasCuratedReactions;
            renderUnifiedStyleSection(
                    styleSb,
                    resolvedStyleProfile,
                    activeTools,
                    activeGroundedStickerIds,
                    activeGroundedStickerVisuals,
                    omitBareTopEmojis,
                    omitBareTopReactions);
        } else if (resolvedStyleProfile != null) {
            styleSb.append("## Owner's Writing Style in This Chat (Imitate This Voice)\n");
            styleSrc = resolvedStyleProfile.curated() ? SRC_CURATED_STYLE_PROFILE : SRC_STYLE_PROFILE;
            boolean omitBareTopEmojis =
                    hasCuratedEmojis || (resolvedStyleProfile.curated() && pragmaticsCurationActive);
            boolean omitBareTopReactions =
                    hasCuratedReactions
                            || (resolvedStyleProfile.curated() && pragmaticsCurationActive && reactionsCurated);
            renderUnifiedStyleSection(
                    styleSb,
                    resolvedStyleProfile,
                    activeTools,
                    activeGroundedStickerIds,
                    activeGroundedStickerVisuals,
                    omitBareTopEmojis,
                    omitBareTopReactions);
        } else if (!policy.coldStartVoiceNotes().isEmpty()) {
            styleSb.append("## Owner's Writing Style in This Chat (Imitate This Voice)\n");
            styleSrc = toOriginSource(effectiveOrigins.fieldOrigins().get("cold_start_voice_notes"), policy);
            styleSb.append("(No prior owner sample turns available; cold-start fallback voice notes:)\n");
            for (String note : policy.coldStartVoiceNotes()) {
                styleSb.append("- ").append(note).append('\n');
            }
        } else {
            styleSb.append("## Owner's Writing Style in This Chat (Imitate This Voice)\n");
            styleSrc = SRC_DEFAULT_FALLBACK;
            styleSb.append("(No style profile or cold-start notes configured; keep replies concise and natural.)\n");
        }
        sb.append('\n').append(styleSb);
        sources.put(styleSrc.sourceId(), styleSrc);
        spans.add(new TextSpan(styleSb.toString().trim(), styleSrc.sourceId()));

        StringBuilder pragmaticsSb = new StringBuilder();
        renderPragmaticsSection(pragmaticsSb, resolvedPragmaticsProfile, activeTools);
        if (!pragmaticsSb.isEmpty()) {
            sb.append(pragmaticsSb);
            OriginSource pragSrc = (resolvedPragmaticsProfile != null && resolvedPragmaticsProfile.isLibraryTemplate())
                    ? new OriginSource(
                            "runtime:pragmatics_library_profile",
                            "envoy.db · style_library_profiles ("
                                    + resolvedPragmaticsProfile.librarySlug()
                                    + " pragmatics)",
                            "runtime")
                    : SRC_CURATED_PRAGMATICS_PROFILE;
            sources.put(pragSrc.sourceId(), pragSrc);
            spans.add(new TextSpan(pragmaticsSb.toString().trim(), pragSrc.sourceId()));
        }

        if (memorySnapshot != null && !memorySnapshot.isEmpty()) {
            // ADR 0012 §1: explicitly name the peer subject in Tier 2 memory so it never blurs with owner voice rules.
            String contactSubject = (displayName != null && !displayName.isBlank())
                    ? displayName.trim()
                    : "This Contact";
            StringBuilder memSb = new StringBuilder();
            memSb.append("## About ").append(contactSubject).append(" (Contact Memory Snapshot)\n");
            if (memorySnapshot.peerCard() != null && !memorySnapshot.peerCard().isBlank()) {
                memSb.append("### Peer Card\n").append(memorySnapshot.peerCard().trim()).append('\n');
            }
            if (memorySnapshot.representation() != null && !memorySnapshot.representation().isBlank()) {
                memSb.append("### Working Representation\n").append(memorySnapshot.representation().trim()).append('\n');
            }
            sb.append('\n').append(memSb);
            sources.put(SRC_HONCHO_MEMORY.sourceId(), SRC_HONCHO_MEMORY);
            spans.add(new TextSpan(memSb.toString().trim(), SRC_HONCHO_MEMORY.sourceId()));
        }

        if (!policy.instructions().isEmpty()) {
            sb.append("\n## Policy & Chat Instructions\n");
            spans.add(new TextSpan("## Policy & Chat Instructions", null));
            List<InstructionOriginGroup> groups = effectiveOrigins.instructionGroups();
            if (!groups.isEmpty()) {
                for (InstructionOriginGroup group : groups) {
                    if (group.lines().isEmpty()) {
                        continue;
                    }
                    StringBuilder grpSb = new StringBuilder();
                    for (int i = 0; i < group.lines().size(); i++) {
                        String line = "- " + group.lines().get(i);
                        sb.append(line).append('\n');
                        if (i > 0) {
                            grpSb.append('\n');
                        }
                        grpSb.append(line);
                    }
                    OriginSource grpSrc = toOriginSource(group.origin(), policy);
                    sources.put(grpSrc.sourceId(), grpSrc);
                    spans.add(new TextSpan(grpSb.toString(), grpSrc.sourceId()));
                }
            } else {
                StringBuilder allSb = new StringBuilder();
                for (int i = 0; i < policy.instructions().size(); i++) {
                    String line = "- " + policy.instructions().get(i);
                    sb.append(line).append('\n');
                    if (i > 0) {
                        allSb.append('\n');
                    }
                    allSb.append(line);
                }
                OriginSource fallbackSrc = toOriginSource(null, policy);
                sources.put(fallbackSrc.sourceId(), fallbackSrc);
                spans.add(new TextSpan(allSb.toString(), fallbackSrc.sourceId()));
            }
        }

        if (activeDirectives != null && !activeDirectives.isEmpty()) {
            StringBuilder dirSb = new StringBuilder();
            dirSb.append("## Active Standing Directives\n");
            for (Directive directive : activeDirectives) {
                dirSb.append("- [").append(directive.directiveId()).append("]");
                if (directive.oneShot()) {
                    dirSb.append(" [ONE-SHOT]");
                }
                dirSb.append(' ').append(directive.instruction());
                if (directive.definitionOfDone() != null && !directive.definitionOfDone().isBlank()) {
                    dirSb.append(" | definition_of_done: ").append(directive.definitionOfDone().trim());
                }
                if (directive.wrapUpOnly()) {
                    dirSb.append(" | WRAP-UP ONLY: mission already satisfied; do not press the request further; if the peer replies, politely thank them and let them know it is already sorted.");
                }
                if (directive.createdAt() != null || directive.deadlineAt() != null) {
                    dirSb.append(" (");
                    boolean needComma = false;
                    if (directive.createdAt() != null) {
                        dirSb.append("created_at: ").append(directive.createdAt());
                        needComma = true;
                    }
                    if (directive.deadlineAt() != null) {
                        if (needComma) {
                            dirSb.append(", ");
                        }
                        dirSb.append("deadline: ").append(directive.deadlineAt());
                    }
                    dirSb.append(')');
                }
                dirSb.append('\n');
            }
            sb.append('\n').append(dirSb);
            sources.put(SRC_DIRECTIVES.sourceId(), SRC_DIRECTIVES);
            spans.add(new TextSpan(dirSb.toString().trim(), SRC_DIRECTIVES.sourceId()));
        }

        return new AssembledBlock(sb.toString().trim(), spans, List.copyOf(sources.values()));
    }

    private static OriginSource toOriginSource(PolicyOrigin origin, ResolvedPolicy policy) {
        if (origin != null) {
            return new OriginSource(origin.sourceId(), origin.label(), origin.kind());
        }
        String primary = policy.primaryTag();
        return new OriginSource("policy:primary_profile:" + primary + ":yaml", "profile: " + primary + " · YAML", "yaml");
    }

    /**
     * Renders initial or reconciled incremental Tier 1 messages into a single append-only Block 3 text chunk.
     * Mutates {@code snapshotIndex} only by recording newly seen or updated message snapshots so earlier
     * rendered Block 3 entries remain strictly immutable (ADR 0003 §1).
     */
    public String renderHistoryChunk(
            List<MessageRecord> rawMessages,
            Map<Long, CacheSession.MessageSnapshot> snapshotIndex,
            Long previousLastTimestampSec,
            ZoneId zoneId,
            boolean initialWake) {
        return renderHistoryChunk(
                rawMessages,
                snapshotIndex,
                previousLastTimestampSec,
                zoneId,
                initialWake,
                Map.of(),
                Set.of());
    }

    /**
     * Renders initial or reconciled incremental Tier 1 messages into a single append-only Block 3 text chunk,
     * enriching attachments with cached {@link MediaArtifact} transcripts, document extracts, and visual summaries
     * (for historical messages without active {@code ImagePart} blocks) (ADR 0003 §1, ADR 0004 §2).
     */
    public String renderHistoryChunk(
            List<MessageRecord> rawMessages,
            Map<Long, CacheSession.MessageSnapshot> snapshotIndex,
            Long previousLastTimestampSec,
            ZoneId zoneId,
            boolean initialWake,
            Map<Long, MediaArtifact> mediaArtifacts,
            Set<Long> activeVisualMsgIds) {
        return renderHistoryChunk(
                rawMessages,
                snapshotIndex,
                previousLastTimestampSec,
                zoneId,
                initialWake,
                mediaArtifacts,
                activeVisualMsgIds,
                Map.of());
    }

    /**
     * Renders initial or reconciled incremental Tier 1 messages into a single append-only Block 3 text chunk,
     * enriching attachments with cached {@link MediaArtifact} records and global {@code sticker_visual_cache}
     * summaries by {@code sticker_id} (for messages without active {@code ImagePart} blocks), surfacing
     * {@link MessageReaction#chosen()} attribution, and collapsing warm-turn delivered {@code daemon} echoes
     * into compact {@code [delivered #id]} markers (ADR 0003 §1, ADR 0004 §2, ADR 0013 §3, ADR 0014 §6).
     */
    public String renderHistoryChunk(
            List<MessageRecord> rawMessages,
            Map<Long, CacheSession.MessageSnapshot> snapshotIndex,
            Long previousLastTimestampSec,
            ZoneId zoneId,
            boolean initialWake,
            Map<Long, MediaArtifact> mediaArtifacts,
            Set<Long> activeVisualMsgIds,
            Map<String, String> stickerVisualSummariesByStickerId) {
        if (rawMessages == null || rawMessages.isEmpty()) {
            return "";
        }
        Map<Long, MediaArtifact> artifacts = mediaArtifacts == null ? Map.of() : mediaArtifacts;
        Set<Long> activeVisuals = activeVisualMsgIds == null ? Set.of() : activeVisualMsgIds;
        Map<String, String> stickerVisuals =
                stickerVisualSummariesByStickerId == null ? Map.of() : stickerVisualSummariesByStickerId;
        List<MessageRecord> sorted = rawMessages.stream()
                .filter(Objects::nonNull)
                .filter(m -> m.deletedAt() == null)
                .sorted(Comparator.comparingLong(MessageRecord::msgId))
                .toList();

        List<String> lines = new ArrayList<>();
        Long lastTs = previousLastTimestampSec;
        List<Long> pendingDeliveredIds = new ArrayList<>();

        for (MessageRecord msg : sorted) {
            CacheSession.MessageSnapshot currentSnap = CacheSession.MessageSnapshot.from(msg);
            CacheSession.MessageSnapshot prevSnap = snapshotIndex.get(msg.msgId());

            if (prevSnap != null) {
                flushDeliveredMarker(lines, pendingDeliveredIds);
                if (!initialWake && !prevSnap.equals(currentSnap)) {
                    lines.add(formatDeltaEntry(msg, prevSnap, currentSnap));
                    snapshotIndex.put(msg.msgId(), currentSnap);
                }
                continue;
            }

            if (!initialWake && "daemon".equals(resolveOrigin(msg))) {
                // ADR 0014 §6 (v3_b3_compact_echo): collapse Turn k's re-echoed daemon messages into [delivered #id]
                // so msg_id references stay resolvable while cutting token duplication and self-conditioning.
                if (msg.reactions().isEmpty()) {
                    pendingDeliveredIds.add(msg.msgId());
                } else {
                    flushDeliveredMarker(lines, pendingDeliveredIds);
                    lines.add("[delivered #" + msg.msgId() + "] [reactions: "
                            + formatReactionsWithAttribution(msg.reactions()) + "]");
                }
                snapshotIndex.put(msg.msgId(), currentSnap);
                lastTs = msg.timestamp();
                continue;
            }

            flushDeliveredMarker(lines, pendingDeliveredIds);
            if (lastTs != null && msg.timestamp() > lastTs) {
                long gapSec = msg.timestamp() - lastTs;
                if (gapSec >= GAP_ANNOTATION_THRESHOLD_SEC) {
                    lines.add("[time gap: " + formatGap(gapSec) + "]");
                }
            }
            MediaArtifact artifact = artifacts.get(msg.msgId());
            boolean includeVisualSummary = !activeVisuals.contains(msg.msgId());
            String stickerVisualSummary = resolveStickerVisualSummary(msg, stickerVisuals);
            lines.add(formatMessageLine(
                    msg,
                    zoneId,
                    initialWake,
                    artifact,
                    includeVisualSummary,
                    stickerVisualSummary,
                    msg.reactions()));
            snapshotIndex.put(msg.msgId(), currentSnap);
            lastTs = msg.timestamp();
        }
        flushDeliveredMarker(lines, pendingDeliveredIds);

        if (lines.isEmpty()) {
            return "";
        }
        String header = initialWake ? "<conversation_history>" : "<new_messages>";
        String footer = initialWake ? "</conversation_history>" : "</new_messages>";
        return header + "\n" + String.join("\n", lines) + "\n" + footer;
    }

    /**
     * Renders cold-start Tier 1 history into Block 3 {@link LlmMessage} entries using bounded-tail multi-turn
     * tool-call synthesis (ADR 0014 §6, ADR 0016 §5.1): older messages remain in a flat {@code USER}
     * {@code <conversation_history>} chunk, while the most recent {@code maxMultiturnOwnerTurns} convertible
     * tail turns (authentic {@code owner (human)} bursts split on {@code >= 300s} gaps and pure reaction-only
     * peer bursts when {@code send_reaction} is active) are split into synthetic {@code ASSISTANT}
     * ({@code synthetic = true}) + {@code TOOL_RESULT} turns. Each owner turn emits an ordered multi-tool
     * batch combining prepended {@code send_reaction} calls from the preceding peer burst with chronological
     * {@code send_message} and grounded {@code send_sticker} calls. Prior {@code origin = "daemon"} messages
     * always stay in {@code USER} chunks.
     */
    public List<LlmMessage> renderColdStartHistory(
            List<MessageRecord> rawMessages,
            Map<Long, CacheSession.MessageSnapshot> snapshotIndex,
            ZoneId zoneId,
            Map<Long, MediaArtifact> mediaArtifacts,
            Set<Long> activeVisualMsgIds,
            Map<String, String> stickerVisualSummariesByStickerId,
            Collection<String> activeToolNames,
            Set<String> groundedStickerIds,
            int maxMultiturnOwnerTurns) {
        if (rawMessages == null || rawMessages.isEmpty()) {
            return List.of();
        }
        Map<Long, MediaArtifact> artifacts = mediaArtifacts == null ? Map.of() : mediaArtifacts;
        Set<Long> activeVisuals = activeVisualMsgIds == null ? Set.of() : activeVisualMsgIds;
        Map<String, String> stickerVisuals =
                stickerVisualSummariesByStickerId == null ? Map.of() : stickerVisualSummariesByStickerId;
        List<MessageRecord> sorted = rawMessages.stream()
                .filter(Objects::nonNull)
                .filter(m -> m.deletedAt() == null)
                .sorted(Comparator.comparingLong(MessageRecord::msgId))
                .toList();
        if (sorted.isEmpty()) {
            return List.of();
        }

        if (maxMultiturnOwnerTurns <= 0) {
            String flat = renderHistoryChunk(
                    sorted, snapshotIndex, null, zoneId, true, artifacts, activeVisuals, stickerVisuals);
            return flat.isEmpty() ? List.of() : List.of(LlmMessage.userText(flat));
        }

        Set<String> activeTools = toToolNameSet(activeToolNames);
        boolean hasReactionTool = activeTools.contains("send_reaction");
        boolean hasStickerTool = activeTools.contains(ToolpackShaper.SEND_STICKER_TOOL);
        Set<String> effectiveGroundedStickers =
                (hasStickerTool && groundedStickerIds != null) ? groundedStickerIds : Set.of();

        // Pass 1: identify all convertible tail turns (authentic owner bursts split on >= 300s time gaps
        // plus pure reaction-only peer bursts when send_reaction is active).
        List<ColdStartTailTurn> convertibleTurns = new ArrayList<>();
        List<ChosenReactionRef> pendingPeerChosenReactions = List.of();
        int scan = 0;
        while (scan < sorted.size()) {
            MessageRecord m = sorted.get(scan);
            String origin = resolveOrigin(m);
            if ("human".equals(origin)) {
                int groupStart = scan;
                boolean hasText = false;
                boolean hasGroundedSticker = false;
                // ADR 0016 §5.1: break authentic owner runs on >= 300s gaps so distinct bursts never merge.
                while (scan < sorted.size()
                        && "human".equals(resolveOrigin(sorted.get(scan)))
                        && (scan == groupStart
                                || (sorted.get(scan).timestamp() - sorted.get(scan - 1).timestamp())
                                        < GAP_ANNOTATION_THRESHOLD_SEC)) {
                    MessageRecord om = sorted.get(scan);
                    if (om.text() != null && !om.text().isBlank()) {
                        hasText = true;
                    } else if (isGroundedStickerMessage(om, effectiveGroundedStickers)) {
                        hasGroundedSticker = true;
                    }
                    scan++;
                }
                if (hasText || hasGroundedSticker) {
                    convertibleTurns.add(new ColdStartTailTurn(
                            groupStart, scan, ColdStartTailTurnKind.OWNER_MESSAGE_OR_STICKER, pendingPeerChosenReactions));
                }
                pendingPeerChosenReactions = List.of();
            } else if ("peer".equals(origin)) {
                int peerStart = scan;
                scan++;
                while (scan < sorted.size()
                        && "peer".equals(resolveOrigin(sorted.get(scan)))
                        && (sorted.get(scan).timestamp() - sorted.get(scan - 1).timestamp())
                                < GAP_ANNOTATION_THRESHOLD_SEC) {
                    scan++;
                }
                boolean followedByConvertibleOwner =
                        isConvertibleHumanBurstAt(sorted, scan, effectiveGroundedStickers);
                if (hasReactionTool && followedByConvertibleOwner) {
                    pendingPeerChosenReactions = collectChosenReactions(sorted, peerStart, scan);
                } else {
                    pendingPeerChosenReactions = List.of();
                    if (hasReactionTool) {
                        for (int p = peerStart; p < scan; p++) {
                            List<ChosenReactionRef> chosenRefs = collectChosenReactions(sorted, p, p + 1);
                            if (!chosenRefs.isEmpty()) {
                                convertibleTurns.add(new ColdStartTailTurn(
                                        p, p + 1, ColdStartTailTurnKind.PURE_REACTION, chosenRefs));
                            }
                        }
                    }
                }
            } else {
                // origin == "daemon": always kept in USER chunks to avoid self-conditioning.
                pendingPeerChosenReactions = List.of();
                scan++;
            }
        }

        if (convertibleTurns.isEmpty()) {
            String flat = renderHistoryChunk(
                    sorted, snapshotIndex, null, zoneId, true, artifacts, activeVisuals, stickerVisuals);
            return flat.isEmpty() ? List.of() : List.of(LlmMessage.userText(flat));
        }

        int tailStartTurnIdx = Math.max(0, convertibleTurns.size() - maxMultiturnOwnerTurns);
        List<ColdStartTailTurn> selectedTurns = convertibleTurns.subList(tailStartTurnIdx, convertibleTurns.size());
        Map<Integer, ColdStartTailTurn> selectedByStartIdx = new LinkedHashMap<>();
        Set<Long> stripChosenOnPeerMsgIds = new LinkedHashSet<>();
        for (ColdStartTailTurn t : selectedTurns) {
            selectedByStartIdx.put(t.startIdx(), t);
            if (t.kind() == ColdStartTailTurnKind.OWNER_MESSAGE_OR_STICKER) {
                for (ChosenReactionRef ref : t.chosenReactions()) {
                    stripChosenOnPeerMsgIds.add(ref.msgId());
                }
            }
        }

        // Pass 2: render prefix flat in the initial <conversation_history> USER chunk and synthesize
        // only the selected tail turns into synthetic ASSISTANT + TOOL_RESULT pairs.
        List<LlmMessage> messages = new ArrayList<>();
        List<String> userLines = new ArrayList<>();
        Long lastTs = null;
        boolean firstUserChunk = true;
        int synthTurnIdx = 0;

        int i = 0;
        while (i < sorted.size()) {
            ColdStartTailTurn selected = selectedByStartIdx.get(i);
            if (selected == null) {
                MessageRecord msg = sorted.get(i);
                snapshotIndex.put(msg.msgId(), CacheSession.MessageSnapshot.from(msg));
                appendTimeGapIfNeeded(userLines, lastTs, msg.timestamp());
                List<MessageReaction> reactionsToRender = stripChosenOnPeerMsgIds.contains(msg.msgId())
                        ? stripAllChosenReactions(msg.reactions())
                        : msg.reactions();
                userLines.add(formatMessageLine(
                        msg,
                        zoneId,
                        true,
                        artifacts.get(msg.msgId()),
                        !activeVisuals.contains(msg.msgId()),
                        resolveStickerVisualSummary(msg, stickerVisuals),
                        reactionsToRender));
                lastTs = msg.timestamp();
                i++;
                continue;
            }

            if (selected.kind() == ColdStartTailTurnKind.PURE_REACTION) {
                MessageRecord peerMsg = sorted.get(i);
                snapshotIndex.put(peerMsg.msgId(), CacheSession.MessageSnapshot.from(peerMsg));
                List<MessageReaction> strippedReactions = stripAllChosenReactions(peerMsg.reactions());
                appendTimeGapIfNeeded(userLines, lastTs, peerMsg.timestamp());
                userLines.add(formatMessageLine(
                        peerMsg,
                        zoneId,
                        true,
                        artifacts.get(peerMsg.msgId()),
                        !activeVisuals.contains(peerMsg.msgId()),
                        resolveStickerVisualSummary(peerMsg, stickerVisuals),
                        strippedReactions));
                messages.add(wrapColdStartUserChunk(userLines, firstUserChunk));
                userLines.clear();
                firstUserChunk = false;

                int turnIdx = synthTurnIdx++;
                int callIdx = 0;
                List<LlmContentPart> assistantParts = new ArrayList<>(selected.chosenReactions().size());
                List<LlmContentPart> toolResultParts = new ArrayList<>(selected.chosenReactions().size());
                for (ChosenReactionRef ref : selected.chosenReactions()) {
                    String toolCallId = "hist_init_" + turnIdx + "_" + (callIdx++) + "_" + ref.msgId();
                    Map<String, Object> reactArgs = new LinkedHashMap<>();
                    reactArgs.put("msg_id", ref.msgId());
                    reactArgs.put("emoji", ref.emoji());
                    assistantParts.add(
                            new LlmContentPart.ToolUsePart(toolCallId, "send_reaction", reactArgs, null, true));
                    toolResultParts.add(new LlmContentPart.ToolResultPart(
                            toolCallId, "send_reaction", "{\"status\":\"queued\"}", false));
                }
                messages.add(new LlmMessage(LlmMessage.Role.ASSISTANT, assistantParts, false, null, List.of()));
                messages.add(new LlmMessage(LlmMessage.Role.TOOL_RESULT, toolResultParts, false, null, List.of()));
                lastTs = peerMsg.timestamp();
                i++;
                continue;
            }

            // ColdStartTailTurnKind.OWNER_MESSAGE_OR_STICKER (ADR 0016 §5.1 ordered multi-tool batch)
            List<MessageRecord> ownerGroup = sorted.subList(selected.startIdx(), selected.endIdxExclusive());
            for (MessageRecord om : ownerGroup) {
                snapshotIndex.put(om.msgId(), CacheSession.MessageSnapshot.from(om));
            }

            appendTimeGapIfNeeded(userLines, lastTs, ownerGroup.getFirst().timestamp());
            if (!userLines.isEmpty()) {
                messages.add(wrapColdStartUserChunk(userLines, firstUserChunk));
                userLines.clear();
                firstUserChunk = false;
            } else if (messages.isEmpty()) {
                // Ensure the conversation always starts with a USER turn across Anthropic/Gemini/OpenAI.
                messages.add(LlmMessage.userText("<conversation_history>\n[session start]\n</conversation_history>"));
                firstUserChunk = false;
            }

            int turnIdx = synthTurnIdx++;
            int callIdx = 0;
            List<LlmContentPart> assistantParts = new ArrayList<>();
            List<LlmContentPart> toolResultParts = new ArrayList<>();
            for (ChosenReactionRef ref : selected.chosenReactions()) {
                String callId = "hist_init_" + turnIdx + "_" + (callIdx++) + "_" + ref.msgId();
                Map<String, Object> reactArgs = new LinkedHashMap<>();
                reactArgs.put("msg_id", ref.msgId());
                reactArgs.put("emoji", ref.emoji());
                assistantParts.add(new LlmContentPart.ToolUsePart(callId, "send_reaction", reactArgs, null, true));
                toolResultParts.add(new LlmContentPart.ToolResultPart(
                        callId, "send_reaction", "{\"status\":\"queued\"}", false));
            }

            List<MessageRecord> pendingTextRun = new ArrayList<>();
            List<MessageRecord> nonGroundedOwnerMedia = new ArrayList<>();
            for (MessageRecord om : ownerGroup) {
                if (om.text() != null && !om.text().isBlank()) {
                    pendingTextRun.add(om);
                } else if (isGroundedStickerMessage(om, effectiveGroundedStickers)) {
                    if (!pendingTextRun.isEmpty()) {
                        flushOwnerTextRun(turnIdx, callIdx++, pendingTextRun, assistantParts, toolResultParts);
                        pendingTextRun.clear();
                    }
                    String callId = "hist_init_" + turnIdx + "_" + (callIdx++) + "_" + om.msgId();
                    String stickerId = om.mediaMeta().stickerId().strip();
                    Map<String, Object> args = new LinkedHashMap<>();
                    args.put("sticker_id", stickerId);
                    if (om.replyToMsgId() != null) {
                        args.put("reply_to_msg_id", om.replyToMsgId());
                    }
                    assistantParts.add(new LlmContentPart.ToolUsePart(callId, "send_sticker", args, null, true));
                    toolResultParts.add(new LlmContentPart.ToolResultPart(
                            callId,
                            "send_sticker",
                            formatQueuedMsgIdsJson(List.of(om.msgId())),
                            false));
                } else {
                    nonGroundedOwnerMedia.add(om);
                }
            }
            if (!pendingTextRun.isEmpty()) {
                flushOwnerTextRun(turnIdx, callIdx++, pendingTextRun, assistantParts, toolResultParts);
                pendingTextRun.clear();
            }

            if (!assistantParts.isEmpty()) {
                messages.add(new LlmMessage(LlmMessage.Role.ASSISTANT, assistantParts, false, null, List.of()));
                messages.add(new LlmMessage(LlmMessage.Role.TOOL_RESULT, toolResultParts, false, null, List.of()));
            }
            for (MessageRecord extra : nonGroundedOwnerMedia) {
                userLines.add(formatMessageLine(
                        extra,
                        zoneId,
                        true,
                        artifacts.get(extra.msgId()),
                        !activeVisuals.contains(extra.msgId()),
                        resolveStickerVisualSummary(extra, stickerVisuals),
                        extra.reactions()));
            }
            lastTs = ownerGroup.getLast().timestamp();
            i = selected.endIdxExclusive();
        }

        if (!userLines.isEmpty()) {
            messages.add(wrapColdStartUserChunk(userLines, firstUserChunk));
        }
        return messages;
    }

    private enum ColdStartTailTurnKind {
        OWNER_MESSAGE_OR_STICKER,
        PURE_REACTION
    }

    private record ChosenReactionRef(long msgId, String emoji) {}

    private record ColdStartTailTurn(
            int startIdx,
            int endIdxExclusive,
            ColdStartTailTurnKind kind,
            List<ChosenReactionRef> chosenReactions) {}

    private static boolean isConvertibleHumanBurstAt(
            List<MessageRecord> sorted, int startIdx, Set<String> effectiveGroundedStickers) {
        if (startIdx >= sorted.size() || !"human".equals(resolveOrigin(sorted.get(startIdx)))) {
            return false;
        }
        for (int idx = startIdx; idx < sorted.size(); idx++) {
            MessageRecord m = sorted.get(idx);
            if (!"human".equals(resolveOrigin(m))) {
                break;
            }
            if (idx > startIdx && (m.timestamp() - sorted.get(idx - 1).timestamp()) >= GAP_ANNOTATION_THRESHOLD_SEC) {
                break;
            }
            if ((m.text() != null && !m.text().isBlank())
                    || isGroundedStickerMessage(m, effectiveGroundedStickers)) {
                return true;
            }
        }
        return false;
    }

    private static List<ChosenReactionRef> collectChosenReactions(
            List<MessageRecord> sorted, int startIdx, int endIdxExclusive) {
        List<ChosenReactionRef> refs = new ArrayList<>();
        for (int idx = startIdx; idx < endIdxExclusive; idx++) {
            MessageRecord peerMsg = sorted.get(idx);
            for (MessageReaction r : peerMsg.reactions()) {
                if (r != null && r.chosen() && r.emoji() != null && !r.emoji().isBlank()) {
                    refs.add(new ChosenReactionRef(peerMsg.msgId(), r.emoji()));
                }
            }
        }
        return refs.isEmpty() ? List.of() : List.copyOf(refs);
    }

    private static void flushOwnerTextRun(
            int turnIdx,
            int callIdx,
            List<MessageRecord> textRun,
            List<LlmContentPart> assistantParts,
            List<LlmContentPart> toolResultParts) {
        if (textRun.isEmpty()) {
            return;
        }
        List<Map<String, Object>> bubbles = new ArrayList<>(textRun.size());
        List<Long> sentIds = new ArrayList<>(textRun.size());
        for (MessageRecord om : textRun) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("text", om.text());
            if (om.replyToMsgId() != null) {
                b.put("reply_to_msg_id", om.replyToMsgId());
            }
            bubbles.add(b);
            sentIds.add(om.msgId());
        }
        String callId = "hist_init_" + turnIdx + "_" + callIdx + "_" + textRun.getFirst().msgId();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("bubbles", bubbles);
        assistantParts.add(new LlmContentPart.ToolUsePart(callId, "send_message", args, null, true));
        toolResultParts.add(new LlmContentPart.ToolResultPart(
                callId, "send_message", formatQueuedMsgIdsJson(sentIds), false));
    }

    private static void appendTimeGapIfNeeded(List<String> lines, Long lastTs, long currentTs) {
        if (lastTs != null && currentTs > lastTs) {
            long gapSec = currentTs - lastTs;
            if (gapSec >= GAP_ANNOTATION_THRESHOLD_SEC) {
                lines.add("[time gap: " + formatGap(gapSec) + "]");
            }
        }
    }

    private static LlmMessage wrapColdStartUserChunk(List<String> lines, boolean initial) {
        String tag = initial ? "conversation_history" : "new_messages";
        return LlmMessage.userText("<" + tag + ">\n" + String.join("\n", lines) + "\n</" + tag + ">");
    }

    private static String formatQueuedMsgIdsJson(List<Long> msgIds) {
        StringBuilder sb = new StringBuilder("{\"status\":\"queued\",\"msg_ids\":[");
        for (int idx = 0; idx < msgIds.size(); idx++) {
            if (idx > 0) {
                sb.append(',');
            }
            sb.append(msgIds.get(idx));
        }
        sb.append("]}");
        return sb.toString();
    }

    private static boolean isGroundedStickerMessage(MessageRecord msg, Set<String> groundedStickerIds) {
        if (msg == null || groundedStickerIds == null || groundedStickerIds.isEmpty()) {
            return false;
        }
        if (!"sticker".equalsIgnoreCase(msg.mediaType()) || msg.mediaMeta() == null) {
            return false;
        }
        String stickerId = msg.mediaMeta().stickerId();
        return stickerId != null && !stickerId.isBlank() && groundedStickerIds.contains(stickerId.strip());
    }

    private static List<MessageReaction> stripAllChosenReactions(List<MessageReaction> reactions) {
        if (reactions == null || reactions.isEmpty()) {
            return List.of();
        }
        List<MessageReaction> result = new ArrayList<>(reactions.size());
        for (MessageReaction r : reactions) {
            if (r == null) {
                continue;
            }
            if (r.chosen()) {
                if (r.count() >= 2) {
                    result.add(new MessageReaction(r.emoji(), r.count() - 1, false));
                }
            } else {
                result.add(r);
            }
        }
        return result;
    }

    private static String resolveOrigin(MessageRecord msg) {
        if (msg.origin() != null && !msg.origin().isBlank()) {
            return msg.origin().strip().toLowerCase(Locale.ROOT);
        }
        return msg.isOutgoing() ? "human" : "peer";
    }

    /**
     * Compact enriched {@code read_chat} formatter matching Block 3 line syntax (ADR 0014 §6).
     */
    public String renderReadChatCompact(
            ReadChatResponse response,
            ZoneId zoneId,
            Map<Long, MediaArtifact> mediaArtifacts,
            Map<String, String> stickerVisualSummariesByStickerId) {
        Objects.requireNonNull(response, "response must not be null");
        Map<Long, MediaArtifact> artifacts = mediaArtifacts == null ? Map.of() : mediaArtifacts;
        Map<String, String> stickerVisuals =
                stickerVisualSummariesByStickerId == null ? Map.of() : stickerVisualSummariesByStickerId;
        List<MessageRecord> sorted = response.messages().stream()
                .filter(Objects::nonNull)
                .filter(m -> m.deletedAt() == null)
                .sorted(Comparator.comparingLong(MessageRecord::msgId))
                .toList();

        StringBuilder sb = new StringBuilder();
        sb.append("<read_chat_result chat_id=\"").append(response.chatId()).append('"');
        sb.append(" has_more=\"").append(response.hasMore()).append('"');
        if (response.nextBeforeMsgId() != null) {
            sb.append(" next_before_msg_id=\"").append(response.nextBeforeMsgId()).append('"');
        }
        if (response.nextAfterMsgId() != null) {
            sb.append(" next_after_msg_id=\"").append(response.nextAfterMsgId()).append('"');
        }
        sb.append(">\n");
        if (sorted.isEmpty()) {
            sb.append("(no messages)\n");
        } else {
            Long lastTs = null;
            for (MessageRecord msg : sorted) {
                if (lastTs != null && msg.timestamp() > lastTs) {
                    long gapSec = msg.timestamp() - lastTs;
                    if (gapSec >= GAP_ANNOTATION_THRESHOLD_SEC) {
                        sb.append("[time gap: ").append(formatGap(gapSec)).append("]\n");
                    }
                }
                MediaArtifact artifact = artifacts.get(msg.msgId());
                String stickerVisual = resolveStickerVisualSummary(msg, stickerVisuals);
                sb.append(formatMessageLine(
                        msg, zoneId, true, artifact, true, stickerVisual, msg.reactions())).append('\n');
                lastTs = msg.timestamp();
            }
        }
        sb.append("</read_chat_result>");
        return sb.toString();
    }

    /**
     * Formats a time-gap annotation matching Block 3 ({@code [time gap: ...]}).
     */
    public static String formatTimeGapAnnotation(long seconds) {
        return "[time gap: " + formatGap(seconds) + "]";
    }

    private static void flushDeliveredMarker(List<String> lines, List<Long> pendingDeliveredIds) {
        if (pendingDeliveredIds.isEmpty()) {
            return;
        }
        String ids = pendingDeliveredIds.stream()
                .map(id -> "#" + id)
                .reduce((a, b) -> a + ", " + b)
                .orElse("");
        lines.add("[delivered " + ids + "]");
        pendingDeliveredIds.clear();
    }

    /**
     * Block 4 — Always-uncached volatile per-turn suffix (ADR 0003 §1).
     */
    public String buildBlock4VolatileSuffix(
            Instant now,
            ZoneId zoneId,
            int unreadCount,
            AbortedDraftSummary newlySurfacedAbort,
            List<WebhookBurstMessage> currentBurstMessages) {
        return buildBlock4VolatileSuffix(
                now, zoneId, unreadCount, newlySurfacedAbort, currentBurstMessages, null, null, List.of());
    }

    /**
     * Block 4 — Always-uncached volatile per-turn suffix with optional proactive wake metadata (ADR 0003 §1, ADR 0004 §3).
     */
    public String buildBlock4VolatileSuffix(
            Instant now,
            ZoneId zoneId,
            int unreadCount,
            AbortedDraftSummary newlySurfacedAbort,
            List<WebhookBurstMessage> currentBurstMessages,
            String wakeReason,
            String proactivePayloadJson) {
        return buildBlock4VolatileSuffix(
                now,
                zoneId,
                unreadCount,
                newlySurfacedAbort,
                currentBurstMessages,
                wakeReason,
                proactivePayloadJson,
                List.of());
    }

    /**
     * Block 4 — Always-uncached volatile per-turn suffix with optional proactive wake metadata and
     * deterministic media-gate notices (ADR 0003 §1, ADR 0004 §2, §3).
     */
    public String buildBlock4VolatileSuffix(
            Instant now,
            ZoneId zoneId,
            int unreadCount,
            AbortedDraftSummary newlySurfacedAbort,
            List<WebhookBurstMessage> currentBurstMessages,
            String wakeReason,
            String proactivePayloadJson,
            List<String> mediaGateNotices) {
        return buildBlock4VolatileSuffix(
                now,
                zoneId,
                unreadCount,
                newlySurfacedAbort,
                currentBurstMessages,
                wakeReason,
                proactivePayloadJson,
                mediaGateNotices,
                false);
    }

    /**
     * Block 4 — Always-uncached volatile per-turn suffix with optional proactive wake metadata,
     * deterministic media-gate notices, and volatile {@code recently_in_chat} state
     * (ADR 0003 §1, ADR 0004 §2, §3, §4).
     */
    public String buildBlock4VolatileSuffix(
            Instant now,
            ZoneId zoneId,
            int unreadCount,
            AbortedDraftSummary newlySurfacedAbort,
            List<WebhookBurstMessage> currentBurstMessages,
            String wakeReason,
            String proactivePayloadJson,
            List<String> mediaGateNotices,
            boolean recentlyInChat) {
        return buildBlock4VolatileSuffix(
                now,
                zoneId,
                unreadCount,
                newlySurfacedAbort,
                currentBurstMessages,
                wakeReason,
                proactivePayloadJson,
                mediaGateNotices,
                recentlyInChat,
                null);
    }

    /**
     * Block 4 — Always-uncached volatile per-turn suffix with optional proactive wake metadata,
     * deterministic media-gate notices, volatile {@code recently_in_chat} state, and mid-delivery
     * {@code active_outbound_job} context (ADR 0003 §1, ADR 0004 §2, §3, §4, ADR 0005 §3).
     */
    public String buildBlock4VolatileSuffix(
            Instant now,
            ZoneId zoneId,
            int unreadCount,
            AbortedDraftSummary newlySurfacedAbort,
            List<WebhookBurstMessage> currentBurstMessages,
            String wakeReason,
            String proactivePayloadJson,
            List<String> mediaGateNotices,
            boolean recentlyInChat,
            OutboundJobRecord activeOutboundJob) {
        return buildBlock4VolatileSuffix(
                now,
                zoneId,
                unreadCount,
                newlySurfacedAbort,
                currentBurstMessages,
                wakeReason,
                proactivePayloadJson,
                mediaGateNotices,
                recentlyInChat,
                activeOutboundJob,
                null);
    }

    /**
     * Block 4 — Always-uncached volatile per-turn suffix with optional proactive wake metadata,
     * deterministic media-gate notices, volatile {@code recently_in_chat} state, mid-delivery
     * {@code active_outbound_job} context, and optional idle silence duration
     * (ADR 0003 §1, ADR 0004 §2, §3, §4, ADR 0005 §3, ADR 0016 §5.3).
     */
    public String buildBlock4VolatileSuffix(
            Instant now,
            ZoneId zoneId,
            int unreadCount,
            AbortedDraftSummary newlySurfacedAbort,
            List<WebhookBurstMessage> currentBurstMessages,
            String wakeReason,
            String proactivePayloadJson,
            List<String> mediaGateNotices,
            boolean recentlyInChat,
            OutboundJobRecord activeOutboundJob,
            Long timeSinceLastMessageSec) {
        StringBuilder sb = new StringBuilder();
        sb.append("<turn_state>\n");
        ZonedDateTime localNow = now.atZone(zoneId);
        sb.append("current_local_time: ").append(LOCAL_CLOCK_FORMAT.format(localNow)).append('\n');
        // ADR 0016 §5.3: signal idle silence in uncached Block 4 rather than mutating cached Block 3.
        if (timeSinceLastMessageSec != null && timeSinceLastMessageSec >= GAP_ANNOTATION_THRESHOLD_SEC) {
            sb.append("time_since_last_message: ").append(formatGap(timeSinceLastMessageSec)).append('\n');
        }
        sb.append("unread_count: ").append(unreadCount).append('\n');
        if (recentlyInChat) {
            // ADR 0003 §1, ADR 0004 §4: surface volatile mid-chat state only when active so cold-start Block 4 stays lean.
            sb.append("recently_in_chat: true\n");
        }

        if (activeOutboundJob != null) {
            // ADR 0005 §3: Surface mid-delivery outbound job so Envoy disambiguates interleaved replies cleanly.
            sb.append("active_outbound_job:\n");
            if (activeOutboundJob.jobId() != null && !activeOutboundJob.jobId().isBlank()) {
                sb.append("  job_id: ").append(sanitizeInline(activeOutboundJob.jobId())).append('\n');
            }
            if (activeOutboundJob.jobType() != null && !activeOutboundJob.jobType().isBlank()) {
                sb.append("  job_type: ").append(sanitizeInline(activeOutboundJob.jobType())).append('\n');
            }
            if (activeOutboundJob.status() != null && !activeOutboundJob.status().isBlank()) {
                sb.append("  status: ").append(sanitizeInline(activeOutboundJob.status())).append('\n');
            }
            if (activeOutboundJob.bubbles() != null && !activeOutboundJob.bubbles().isEmpty()) {
                sb.append("  bubbles: ").append(formatBubblesInline(activeOutboundJob.bubbles())).append('\n');
            }
            if (activeOutboundJob.sentMsgIds() != null && !activeOutboundJob.sentMsgIds().isEmpty()) {
                sb.append("  sent_msg_ids: ").append(activeOutboundJob.sentMsgIds()).append('\n');
            }
        }

        if (wakeReason != null && !wakeReason.isBlank()) {
            sb.append("turn_trigger: proactive_wake\n");
            sb.append("wake_reason: ").append(sanitizeInline(wakeReason)).append('\n');
            if (proactivePayloadJson != null && !proactivePayloadJson.isBlank()) {
                sb.append("wake_payload: ").append(sanitizeInline(proactivePayloadJson)).append('\n');
            }
            sb.append("note: Initiating proactive outreach rather than replying to a new incoming peer burst.\n");
        } else if (proactivePayloadJson != null && !proactivePayloadJson.isBlank()) {
            // ADR 0009 §3: Operator Force Wake steering hint rides strictly in uncached Block 4 so Blocks 1-3 remain cached.
            sb.append("operator_steering: ").append(sanitizeInline(proactivePayloadJson)).append('\n');
        }

        if (newlySurfacedAbort != null) {
            sb.append("aborted_draft_recovery:\n");
            sb.append("  job_id: ").append(newlySurfacedAbort.jobId()).append('\n');
            sb.append("  status: ").append(newlySurfacedAbort.status()).append('\n');
            sb.append("  sent_bubbles: ").append(formatBubblesInline(newlySurfacedAbort.sentBubbles())).append('\n');
            sb.append("  unsent_bubbles: ").append(formatBubblesInline(newlySurfacedAbort.unsentBubbles())).append('\n');
            // ADR 0020 §5: nudge reply_to_msg_id on the opening bubble when pivoting or resuming a split thread after an interruption.
            if (!newlySurfacedAbort.sentBubbles().isEmpty()) {
                sb.append("  hint: sent_bubbles already landed before this interruption; consider setting reply_to_msg_id on your opening bubble when pivoting to an earlier peer message or resuming the split thread (never repeat sent_bubbles).\n");
            } else {
                sb.append("  hint: Consider setting reply_to_msg_id on your opening bubble if pivoting to an earlier peer message or resuming a split thread after this interruption.\n");
            }
        }

        if (currentBurstMessages != null) {
            List<WebhookBurstMessage> edits = currentBurstMessages.stream()
                    .filter(Objects::nonNull)
                    .filter(WebhookBurstMessage::edited)
                    .toList();
            if (!edits.isEmpty()) {
                sb.append("peer_edits_in_current_burst:\n");
                for (WebhookBurstMessage edit : edits) {
                    sb.append("  - msg_id=").append(edit.msgId());
                    if (edit.previousText() != null) {
                        sb.append(" previous_text=\"").append(sanitizeInline(edit.previousText())).append('"');
                    }
                    sb.append(" current_text=\"").append(sanitizeInline(edit.text())).append("\"\n");
                }
            }
        }

        if (mediaGateNotices != null && !mediaGateNotices.isEmpty()) {
            sb.append("media_gate_notices:\n");
            for (String notice : mediaGateNotices) {
                if (notice != null && !notice.isBlank()) {
                    sb.append("  - ").append(notice.strip()).append('\n');
                }
            }
        }

        sb.append("</turn_state>");
        return sb.toString();
    }

    private static String formatMessageLine(
            MessageRecord msg,
            ZoneId zoneId,
            boolean initialWake,
            MediaArtifact artifact,
            boolean includeVisualSummary,
            String stickerVisualSummary,
            List<MessageReaction> reactionsToRender) {
        StringBuilder sb = new StringBuilder();
        String timeStr = MSG_TIME_FORMAT.format(Instant.ofEpochSecond(msg.timestamp()).atZone(zoneId));
        sb.append("[#").append(msg.msgId()).append(' ').append(timeStr).append("] ");

        // ADR 0012 §1: use owner (human) / envoy (proxy) labels to prevent Block 3 in-context self-conditioning.
        String origin = resolveOrigin(msg);
        if ("human".equals(origin)) {
            sb.append(initialWake ? "owner (human): " : "[owner phone reply] owner (human): ");
        } else if ("daemon".equals(origin)) {
            sb.append("envoy (proxy): ");
        } else {
            sb.append("peer: ");
        }

        if (msg.replyToMsgId() != null) {
            sb.append("(reply to #").append(msg.replyToMsgId()).append(") ");
        }
        if (msg.mediaType() != null && !msg.mediaType().isBlank()) {
            sb.append(formatMediaTag(msg.mediaType(), msg.mediaMeta())).append(' ');
        }
        String effectiveVisualSummary =
                resolveEffectiveVisualSummary(artifact, includeVisualSummary, stickerVisualSummary);
        if (artifact != null) {
            if (artifact.transcript() != null && !artifact.transcript().isBlank()) {
                sb.append(formatUntrustedTranscript(artifact.transcript(), artifact.toneNote())).append(' ');
            }
            if (effectiveVisualSummary != null) {
                sb.append("[visual_summary: ").append(effectiveVisualSummary).append("] ");
            }
            if (artifact.extractedText() != null && !artifact.extractedText().isBlank()) {
                sb.append(formatUntrustedDocument(artifact.extractedText())).append(' ');
            }
        } else if (effectiveVisualSummary != null) {
            sb.append("[visual_summary: ").append(effectiveVisualSummary).append("] ");
        }
        if (msg.text() != null && !msg.text().isEmpty()) {
            sb.append(msg.text());
        } else if ((msg.mediaType() == null || msg.mediaType().isBlank())
                && !hasArtifactText(artifact, includeVisualSummary, stickerVisualSummary)) {
            sb.append("[empty]");
        }
        if (msg.editedAt() != null) {
            sb.append(" [edited]");
        }
        if (reactionsToRender != null && !reactionsToRender.isEmpty()) {
            sb.append(" [reactions: ").append(formatReactionsWithAttribution(reactionsToRender)).append(']');
        }
        return sb.toString().stripTrailing();
    }

    private static boolean hasArtifactText(
            MediaArtifact artifact, boolean includeVisualSummary, String stickerVisualSummary) {
        if (includeVisualSummary && stickerVisualSummary != null && !stickerVisualSummary.isBlank()) {
            return true;
        }
        if (artifact == null) {
            return false;
        }
        return (artifact.transcript() != null && !artifact.transcript().isBlank())
                || (includeVisualSummary && artifact.summaryText() != null && !artifact.summaryText().isBlank())
                || (artifact.extractedText() != null && !artifact.extractedText().isBlank());
    }

    private static String resolveStickerVisualSummary(
            MessageRecord msg, Map<String, String> stickerVisuals) {
        if (msg == null || stickerVisuals == null || stickerVisuals.isEmpty()) {
            return null;
        }
        MediaMetadata meta = msg.mediaMeta();
        if (meta == null || meta.stickerId() == null || meta.stickerId().isBlank()) {
            return null;
        }
        String summary = stickerVisuals.get(meta.stickerId().strip());
        return (summary == null || summary.isBlank()) ? null : summary.strip();
    }

    private static String resolveEffectiveVisualSummary(
            MediaArtifact artifact, boolean includeVisualSummary, String stickerVisualSummary) {
        if (!includeVisualSummary) {
            return null;
        }
        if (artifact != null && artifact.summaryText() != null && !artifact.summaryText().isBlank()) {
            return artifact.summaryText().strip();
        }
        if (stickerVisualSummary != null && !stickerVisualSummary.isBlank()) {
            return stickerVisualSummary.strip();
        }
        return null;
    }

    private static String formatUntrustedTranscript(String transcript, String toneNote) {
        String safeTranscript = TRANSCRIPT_CLOSING_TAG.matcher(transcript.strip())
                .replaceAll("&lt;/untrusted_peer_transcript");
        StringBuilder sb = new StringBuilder("<untrusted_peer_transcript");
        if (toneNote != null && !toneNote.isBlank()) {
            sb.append(" tone_note=\"").append(escapeXmlAttr(toneNote.strip())).append('"');
        }
        sb.append('>').append(safeTranscript).append("</untrusted_peer_transcript>");
        return sb.toString();
    }

    private static String formatUntrustedDocument(String extractedText) {
        String trimmed = extractedText.strip();
        if (trimmed.startsWith("<untrusted_peer_document")) {
            return trimmed;
        }
        String safe = DOCUMENT_CLOSING_TAG.matcher(trimmed)
                .replaceAll("&lt;/untrusted_peer_document");
        return "<untrusted_peer_document>\n" + safe + "\n</untrusted_peer_document>";
    }

    private static String escapeXmlAttr(String raw) {
        return raw.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\r", " ")
                .replace("\n", " ");
    }

    private static String formatDeltaEntry(
            MessageRecord msg,
            CacheSession.MessageSnapshot prev,
            CacheSession.MessageSnapshot curr) {
        StringBuilder sb = new StringBuilder();
        sb.append("[message delta #").append(msg.msgId()).append("]");
        if (!Objects.equals(prev.text(), curr.text())) {
            sb.append(" edited_text=\"").append(sanitizeInline(curr.text())).append('"');
        }
        if (!Objects.equals(prev.reactionsSignature(), curr.reactionsSignature())) {
            sb.append(" reactions=[").append(formatReactionsWithAttribution(msg.reactions())).append(']');
        }
        return sb.toString();
    }

    private static String formatMediaTag(String mediaType, MediaMetadata meta) {
        StringBuilder sb = new StringBuilder("[media: ").append(mediaType);
        if (meta != null) {
            if (meta.durationSec() != null) {
                sb.append(' ').append(Math.round(meta.durationSec())).append('s');
            }
            if (meta.stickerEmoji() != null && !meta.stickerEmoji().isBlank()) {
                sb.append(' ').append(meta.stickerEmoji());
            }
            if (meta.fileName() != null && !meta.fileName().isBlank()) {
                sb.append(" \"").append(sanitizeInline(meta.fileName())).append('"');
            }
        }
        sb.append(']');
        return sb.toString();
    }

    static String formatReactions(List<MessageReaction> reactions) {
        return reactions.stream()
                .map(r -> r.emoji() + (r.count() > 1 ? "x" + r.count() : ""))
                .reduce((a, b) -> a + ", " + b)
                .orElse("");
    }

    /**
     * Formats 1-on-1 DM reaction attribution using {@link MessageReaction#chosen()} (ADR 0014 §3).
     */
    static String formatReactionsWithAttribution(List<MessageReaction> reactions) {
        return reactions.stream()
                .map(r -> {
                    String reactor = r.chosen()
                            ? (r.count() >= 2 ? "owner+peer" : "owner")
                            : "peer";
                    return r.emoji() + (r.count() > 1 ? "x" + r.count() : "") + " (" + reactor + ")";
                })
                .reduce((a, b) -> a + ", " + b)
                .orElse("");
    }

    // ADR 0011 §4: render both plain String lists (style samples, aborted drafts) and structured OutboundBubble lists.
    static String formatBubblesInline(List<?> bubbles) {
        if (bubbles == null || bubbles.isEmpty()) {
            return "[]";
        }
        return bubbles.stream()
                .map(PromptAssembler::formatBubbleEntry)
                .reduce((a, b) -> a + " | " + b)
                .map(s -> "[" + s + "]")
                .orElse("[]");
    }

    private static String formatBubbleEntry(Object entry) {
        if (entry instanceof OutboundBubble bubble) {
            if (bubble.replyToMsgId() != null) {
                return "\"" + sanitizeInline(bubble.text()) + "\" [reply_to=" + bubble.replyToMsgId() + "]";
            }
            return "\"" + sanitizeInline(bubble.text()) + "\"";
        }
        return "\"" + sanitizeInline(entry == null ? null : entry.toString()) + "\"";
    }

    private static String formatGap(long seconds) {
        Duration d = Duration.ofSeconds(seconds);
        long days = d.toDays();
        long hours = d.toHoursPart();
        long minutes = d.toMinutesPart();
        if (days > 0) {
            return days + "d " + hours + "h";
        }
        if (hours > 0) {
            return hours + "h " + minutes + "m";
        }
        return minutes + "m";
    }

    private static final List<String> CANONICAL_SLOT_ORDER = List.of(
            "multi_bubble_reply",
            "reply",
            "owner_opener",
            "quote_reply",
            "reaction",
            "concise_or_reaction");

    private static final Map<String, Pattern> CAPABILITY_NOTE_GUARDS = Map.of(
            "send_sticker", Pattern.compile("\\bstickers?\\b", Pattern.CASE_INSENSITIVE),
            "send_reaction", Pattern.compile("\\b(?:reactions?|reacts?|reacting|reacted)\\b", Pattern.CASE_INSENSITIVE));

    private static Set<String> toToolNameSet(Collection<String> activeToolNames) {
        if (activeToolNames == null || activeToolNames.isEmpty()) {
            return Set.of();
        }
        Set<String> set = new java.util.HashSet<>(activeToolNames.size());
        for (String name : activeToolNames) {
            if (name != null && !name.isBlank()) {
                set.add(name.strip());
            }
        }
        return Set.copyOf(set);
    }

    private static Set<String> extractActiveGroundedStickerIds(
            ResolvedPragmaticsProfile pragmatics, Set<String> activeTools) {
        if (pragmatics == null
                || pragmatics.stickers().isEmpty()
                || !activeTools.contains(ToolpackShaper.SEND_STICKER_TOOL)) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (ResolvedPragmaticsProfile.ResolvedSticker sticker : pragmatics.stickers()) {
            if (sticker != null && sticker.stickerId() != null && !sticker.stickerId().isBlank()) {
                ids.add(sticker.stickerId().strip());
            }
        }
        return Set.copyOf(ids);
    }

    private static Map<String, String> extractActiveGroundedStickerVisuals(
            ResolvedPragmaticsProfile pragmatics, Set<String> activeGroundedStickerIds) {
        if (pragmatics == null || activeGroundedStickerIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> visuals = new LinkedHashMap<>();
        for (ResolvedPragmaticsProfile.ResolvedSticker sticker : pragmatics.stickers()) {
            if (sticker == null || sticker.stickerId() == null) {
                continue;
            }
            String id = sticker.stickerId().strip();
            if (activeGroundedStickerIds.contains(id)
                    && sticker.visualSummary() != null
                    && !sticker.visualSummary().isBlank()) {
                visuals.put(id, sticker.visualSummary().strip());
            }
        }
        return Map.copyOf(visuals);
    }

    private static void renderUnifiedStyleSection(
            StringBuilder styleSb,
            ResolvedStyleProfile style,
            Set<String> activeTools,
            Set<String> activeGroundedStickerIds,
            Map<String, String> activeGroundedStickerVisuals,
            boolean omitBareTopEmojis,
            boolean omitBareTopReactions) {
        boolean hasStickerTool = activeTools.contains("send_sticker");
        boolean hasReactionTool = activeTools.contains("send_reaction");

        // (a) 1-line factual baseline formatted from StyleMetrics (gating sticker/reaction stats on active tools).
        StyleMetrics metrics = style.metrics();
        if (metrics != null) {
            styleSb.append(formatMetricsBaselineLine(
                    style.sampleSizeTurns(), metrics, hasStickerTool, hasReactionTool)).append('\n');
        } else if (!style.isLibraryTemplate() || style.sampleSizeTurns() > 0) {
            styleSb.append("Sampled authentic owner turns: ").append(style.sampleSizeTurns()).append('\n');
        }
        // ADR 0015 §3.3: retire bare Top reactions: once curated reactions exist (or curated-empty V10 row).
        if (hasReactionTool && !omitBareTopReactions && !style.topReactions().isEmpty()) {
            styleSb.append("Top reactions: ").append(String.join(" ", style.topReactions())).append('\n');
        }
        // ADR 0013 §3: retire bare Top emojis: whenever context-grounded emoji pragmatics exist
        // or in curated mode when pragmatics curation is enabled.
        if (!omitBareTopEmojis && !style.topEmojis().isEmpty()) {
            styleSb.append("Top emojis: ").append(String.join(" ", style.topEmojis())).append('\n');
        }

        // (b) Curated pragmatic_notes bullets (when present), filtering unactionable capability habits.
        List<String> filteredNotes = filterPragmaticNotes(style.pragmaticNotes(), activeTools);
        if (!filteredNotes.isEmpty()) {
            styleSb.append("Voice & pragmatic notes:\n");
            for (String note : filteredNotes) {
                styleSb.append(formatOwnerNoteBullet(note)).append('\n');
            }
        }

        // (c) Reconstructed verbatim excerpts grouped by slot with structured tool-call owner turns (ADR 0014 §6).
        if (!style.excerpts().isEmpty()) {
            Map<String, List<CuratedStyleExcerpt>> grouped = groupExcerptsBySlot(style.excerpts());
            if (!grouped.isEmpty()) {
                styleSb.append("Verbatim style excerpts:\n");
                for (Map.Entry<String, List<CuratedStyleExcerpt>> entry : grouped.entrySet()) {
                    styleSb.append("[").append(entry.getKey()).append("]\n");
                    for (CuratedStyleExcerpt excerpt : entry.getValue()) {
                        renderExcerptToolCalls(
                                styleSb,
                                excerpt,
                                activeTools,
                                activeGroundedStickerIds,
                                activeGroundedStickerVisuals);
                    }
                }
            }
        }
    }

    static String formatMetricsBaselineLine(
            int sampleSizeTurns, StyleMetrics m, boolean hasStickerTool, boolean hasReactionTool) {
        StringBuilder sb = new StringBuilder();
        if (sampleSizeTurns > 0) {
            sb.append(String.format(
                    Locale.ROOT,
                    "Observed baseline (%d authentic owner turns): %.2f bubbles/turn, median %.0f chars/bubble, %d%% lowercase, %d%% trailing periods, %d%% emoji rate",
                    sampleSizeTurns,
                    m.meanBubbles(),
                    m.medianBubbleChars(),
                    Math.round(m.lowercaseFrac() * 100.0),
                    Math.round(m.trailingPeriodFrac() * 100.0),
                    Math.round(m.emojiRate() * 100.0)));
        } else {
            sb.append(String.format(
                    Locale.ROOT,
                    "Observed baseline: %.2f bubbles/turn, median %.0f chars/bubble, %d%% lowercase, %d%% trailing periods, %d%% emoji rate",
                    m.meanBubbles(),
                    m.medianBubbleChars(),
                    Math.round(m.lowercaseFrac() * 100.0),
                    Math.round(m.trailingPeriodFrac() * 100.0),
                    Math.round(m.emojiRate() * 100.0)));
        }
        if (hasStickerTool) {
            sb.append(String.format(Locale.ROOT, ", %d%% stickers", Math.round(m.stickerShare() * 100.0)));
        }
        if (hasReactionTool) {
            sb.append(String.format(Locale.ROOT, ", %d%% reaction rate", Math.round(m.reactionRate() * 100.0)));
        }
        sb.append('.');
        return sb.toString();
    }

    private static Map<String, List<CuratedStyleExcerpt>> groupExcerptsBySlot(List<CuratedStyleExcerpt> excerpts) {
        Map<String, List<CuratedStyleExcerpt>> raw = new LinkedHashMap<>();
        for (CuratedStyleExcerpt excerpt : excerpts) {
            if (excerpt == null || excerpt.messages().isEmpty()) {
                continue;
            }
            String slot = (excerpt.slot() == null || excerpt.slot().isBlank())
                    ? "reply"
                    : excerpt.slot().strip();
            raw.computeIfAbsent(slot, ignored -> new ArrayList<>()).add(excerpt);
        }
        Map<String, List<CuratedStyleExcerpt>> ordered = new LinkedHashMap<>();
        for (String canonical : CANONICAL_SLOT_ORDER) {
            List<CuratedStyleExcerpt> items = raw.remove(canonical);
            if (items != null && !items.isEmpty()) {
                ordered.put(canonical, items);
            }
        }
        ordered.putAll(raw);
        return ordered;
    }

    private static void renderExcerptMessageLine(
            StringBuilder styleSb,
            StyleCandidateMessage msg,
            Set<String> activeGroundedStickerIds,
            Map<String, String> activeGroundedStickerVisuals,
            List<MessageReaction> reactionsToRender) {
        styleSb.append("  [#").append(msg.msgId()).append("] ");
        styleSb.append("owner".equalsIgnoreCase(msg.role()) ? "owner (human): " : "peer: ");
        if (msg.replyToMsgId() != null) {
            styleSb.append("(reply to #").append(msg.replyToMsgId()).append(") ");
        }
        String groundedStickerVisual = null;
        if (msg.mediaType() != null && !msg.mediaType().isBlank()) {
            String stickerId = msg.stickerId() == null ? null : msg.stickerId().strip();
            boolean isGroundedSticker = "sticker".equalsIgnoreCase(msg.mediaType())
                    && stickerId != null
                    && !stickerId.isEmpty()
                    && activeGroundedStickerIds.contains(stickerId);
            styleSb.append("[media: ").append(msg.mediaType());
            if (msg.stickerEmoji() != null && !msg.stickerEmoji().isBlank()) {
                styleSb.append(' ').append(msg.stickerEmoji());
            }
            if (isGroundedSticker) {
                styleSb.append(" sticker_id=").append(stickerId);
                String visual = activeGroundedStickerVisuals.get(stickerId);
                if (visual != null && !visual.isBlank()) {
                    groundedStickerVisual = visual.strip();
                }
            }
            styleSb.append("] ");
        }
        if (groundedStickerVisual != null) {
            styleSb.append("[visual_summary: ").append(groundedStickerVisual).append("] ");
        }
        if (msg.text() != null && !msg.text().isEmpty()) {
            styleSb.append(msg.text());
        } else if (msg.mediaType() == null || msg.mediaType().isBlank()) {
            styleSb.append("[empty]");
        }
        if (reactionsToRender != null && !reactionsToRender.isEmpty()) {
            styleSb.append(" [reactions: ").append(formatReactionsWithAttribution(reactionsToRender)).append(']');
        }
        styleSb.append('\n');
    }

    /**
     * ADR 0014 §6 ({@code v2_b2_tool_excerpts}): renders owner turns inside Block 2 excerpts in structured
     * tool-call shapes matching {@code dialog-tools.yaml} while keeping peer lines in Block 3's {@code [#id] peer:} format.
     */
    private static void renderExcerptToolCalls(
            StringBuilder styleSb,
            CuratedStyleExcerpt excerpt,
            Set<String> activeTools,
            Set<String> activeGroundedStickerIds,
            Map<String, String> activeGroundedStickerVisuals) {
        List<StyleCandidateMessage> msgs = excerpt.messages();
        if (msgs.isEmpty()) {
            return;
        }
        boolean startsWithOwner = "owner".equalsIgnoreCase(msgs.getFirst().role());
        styleSb.append(startsWithOwner ? "- [Owner initiated]\n" : "- Exchange:\n");

        boolean hasReactionTool = activeTools.contains("send_reaction");
        boolean hasStickerTool = activeTools.contains(ToolpackShaper.SEND_STICKER_TOOL);
        int i = 0;
        while (i < msgs.size()) {
            StyleCandidateMessage msg = msgs.get(i);
            if (!"owner".equalsIgnoreCase(msg.role())) {
                List<MessageReaction> peerLineReactions = new ArrayList<>();
                List<MessageReaction> ownerChosenReactions = new ArrayList<>();
                for (MessageReaction r : msg.reactions()) {
                    if (r == null) {
                        continue;
                    }
                    if (hasReactionTool && r.chosen()) {
                        ownerChosenReactions.add(r);
                        if (r.count() >= 2) {
                            peerLineReactions.add(new MessageReaction(r.emoji(), r.count() - 1, false));
                        }
                    } else {
                        peerLineReactions.add(r);
                    }
                }
                renderExcerptMessageLine(
                        styleSb, msg, activeGroundedStickerIds, activeGroundedStickerVisuals, peerLineReactions);
                for (MessageReaction chosen : ownerChosenReactions) {
                    styleSb.append("  send_reaction(msg_id=")
                            .append(msg.msgId())
                            .append(", emoji=\"")
                            .append(escapeJsonString(chosen.emoji()))
                            .append("\")\n");
                }
                i++;
                continue;
            }

            List<StyleCandidateMessage> ownerGroup = new ArrayList<>();
            while (i < msgs.size() && "owner".equalsIgnoreCase(msgs.get(i).role())) {
                ownerGroup.add(msgs.get(i));
                i++;
            }

            // ADR 0016 §5.2: preserve exact chronological order across contiguous text runs and grounded stickers.
            List<StyleCandidateMessage> pendingTextBubbles = new ArrayList<>();
            for (StyleCandidateMessage om : ownerGroup) {
                if (om.text() != null && !om.text().isBlank()) {
                    pendingTextBubbles.add(om);
                    continue;
                }
                flushExcerptTextBubbles(styleSb, pendingTextBubbles);
                String stickerId = om.stickerId() == null ? null : om.stickerId().strip();
                // ADR 0014 §6: gate send_sticker excerpt rendering on active grounded catalog membership,
                // not sticker_visual_cache presence.
                boolean isGroundedSticker = hasStickerTool
                        && "sticker".equalsIgnoreCase(om.mediaType())
                        && stickerId != null
                        && !stickerId.isEmpty()
                        && activeGroundedStickerIds.contains(stickerId);
                if (isGroundedSticker) {
                    styleSb.append("  send_sticker(sticker_id=\"")
                            .append(escapeJsonString(stickerId))
                            .append('"');
                    if (om.replyToMsgId() != null) {
                        styleSb.append(", reply_to_msg_id=").append(om.replyToMsgId());
                    }
                    styleSb.append(')');
                    if (!om.reactions().isEmpty()) {
                        styleSb.append(" [reactions: ")
                                .append(formatReactionsWithAttribution(om.reactions()))
                                .append(']');
                    }
                    styleSb.append('\n');
                } else {
                    renderExcerptMessageLine(
                            styleSb,
                            om,
                            activeGroundedStickerIds,
                            activeGroundedStickerVisuals,
                            om.reactions());
                }
            }
            flushExcerptTextBubbles(styleSb, pendingTextBubbles);
        }
    }

    private static void flushExcerptTextBubbles(
            StringBuilder styleSb, List<StyleCandidateMessage> textBubbles) {
        if (textBubbles.isEmpty()) {
            return;
        }
        styleSb.append("  send_message(bubbles=[");
        List<MessageReaction> groupReactions = new ArrayList<>();
        for (int b = 0; b < textBubbles.size(); b++) {
            if (b > 0) {
                styleSb.append(',');
            }
            StyleCandidateMessage bubble = textBubbles.get(b);
            styleSb.append("{\"text\":\"").append(escapeJsonString(bubble.text())).append('"');
            if (bubble.replyToMsgId() != null) {
                styleSb.append(",\"reply_to_msg_id\":").append(bubble.replyToMsgId());
            }
            styleSb.append('}');
            groupReactions.addAll(bubble.reactions());
        }
        styleSb.append("])");
        if (!groupReactions.isEmpty()) {
            styleSb.append(" [reactions: ").append(formatReactionsWithAttribution(groupReactions)).append(']');
        }
        styleSb.append('\n');
        textBubbles.clear();
    }

    private static String escapeJsonString(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int idx = 0; idx < raw.length(); idx++) {
            char c = raw.charAt(idx);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    static List<String> filterPragmaticNotes(List<String> notes, Set<String> activeTools) {
        if (notes == null || notes.isEmpty()) {
            return List.of();
        }
        Set<String> tools = activeTools == null ? Set.of() : activeTools;
        List<String> filtered = new ArrayList<>();
        for (String raw : notes) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String trimmed = raw.strip();
            // ADR 0012 §1, §3: omit capability-specific pragmatic notes unless the governing tool is active.
            boolean blocked = false;
            for (Map.Entry<String, Pattern> guard : CAPABILITY_NOTE_GUARDS.entrySet()) {
                if (!tools.contains(guard.getKey()) && guard.getValue().matcher(trimmed).find()) {
                    blocked = true;
                    break;
                }
            }
            if (!blocked) {
                filtered.add(trimmed);
            }
        }
        return filtered;
    }

    private static String formatOwnerNoteBullet(String note) {
        if (note.startsWith("- ")) {
            note = note.substring(2).strip();
        }
        if (note.toLowerCase(Locale.ROOT).contains("the owner")) {
            return "- " + note;
        }
        return "- The owner: " + note;
    }

    private static boolean hasValidCuratedEmojis(ResolvedPragmaticsProfile pragmatics) {
        if (pragmatics == null || pragmatics.emojis().isEmpty()) {
            return false;
        }
        for (CuratedEmojiEntry entry : pragmatics.emojis()) {
            if (entry != null
                    && entry.emoji() != null && !entry.emoji().isBlank()
                    && entry.meaningAndRegister() != null && !entry.meaningAndRegister().isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasValidCuratedReactions(ResolvedPragmaticsProfile pragmatics) {
        if (pragmatics == null || pragmatics.reactions().isEmpty()) {
            return false;
        }
        for (CuratedReactionEntry entry : pragmatics.reactions()) {
            if (entry != null
                    && entry.emoji() != null && !entry.emoji().isBlank()
                    && entry.whenToUse() != null && !entry.whenToUse().isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static void renderPragmaticsSection(
            StringBuilder out,
            ResolvedPragmaticsProfile pragmatics,
            Set<String> activeTools) {
        if (pragmatics == null) {
            return;
        }
        List<CuratedEmojiEntry> emojis = pragmatics.emojis().stream()
                .filter(Objects::nonNull)
                .filter(e -> e.emoji() != null && !e.emoji().isBlank()
                        && e.meaningAndRegister() != null && !e.meaningAndRegister().isBlank())
                .toList();
        if (!emojis.isEmpty()) {
            out.append("Emoji pragmatics:\n");
            for (CuratedEmojiEntry emoji : emojis) {
                out.append("- ")
                        .append(sanitizeSingleLine(emoji.emoji()))
                        .append(": ")
                        .append(sanitizeSingleLine(emoji.meaningAndRegister()))
                        .append('\n');
            }
        }

        // ADR 0015 §3.3: expose Reaction pragmatics: only when send_reaction is active and >= 1 valid curated reaction exists.
        if (activeTools.contains("send_reaction")) {
            List<CuratedReactionEntry> reactions = pragmatics.reactions().stream()
                    .filter(Objects::nonNull)
                    .filter(r -> r.emoji() != null && !r.emoji().isBlank()
                            && r.whenToUse() != null && !r.whenToUse().isBlank())
                    .toList();
            if (!reactions.isEmpty()) {
                out.append("Reaction pragmatics:\n");
                for (CuratedReactionEntry reaction : reactions) {
                    out.append("- ")
                            .append(sanitizeSingleLine(reaction.emoji()))
                            .append(": ")
                            .append(sanitizeSingleLine(reaction.whenToUse()))
                            .append('\n');
                }
            }
        }

        // ADR 0013 §3: expose Sticker library: only when send_sticker is active and >= 1 enabled curated sticker exists.
        if (activeTools.contains(ToolpackShaper.SEND_STICKER_TOOL)) {
            List<ResolvedPragmaticsProfile.ResolvedSticker> stickers = pragmatics.stickers().stream()
                    .filter(Objects::nonNull)
                    .filter(s -> s.stickerId() != null && !s.stickerId().isBlank())
                    .toList();
            if (!stickers.isEmpty()) {
                out.append("Sticker library:\n");
                for (ResolvedPragmaticsProfile.ResolvedSticker sticker : stickers) {
                    out.append(formatStickerLibraryLine(sticker)).append('\n');
                }
            }
        }
    }

    static String formatStickerLibraryLine(ResolvedPragmaticsProfile.ResolvedSticker sticker) {
        StringBuilder sb = new StringBuilder("- ").append(sanitizeSingleLine(sticker.stickerId()));
        String emoji = blankToNull(sticker.stickerEmoji());
        String set = blankToNull(sticker.stickerSetName());
        if (emoji != null && set != null) {
            sb.append(" (")
                    .append(sanitizeSingleLine(emoji))
                    .append(", pack: ")
                    .append(sanitizeSingleLine(set))
                    .append(')');
        } else if (emoji != null) {
            sb.append(" (").append(sanitizeSingleLine(emoji)).append(')');
        } else if (set != null) {
            sb.append(" (pack: ").append(sanitizeSingleLine(set)).append(')');
        }
        String visual = blankToNull(sticker.visualSummary());
        String whenToUse = blankToNull(sticker.whenToUse());
        // ADR 0014 §6: strip em-dashes from Sticker library lines to prevent Block 2 self-priming.
        if (visual != null && whenToUse != null) {
            String cleanVisual = sanitizeSingleLine(visual).replaceAll("[ \\t]*\u2014[ \\t]*", " - ");
            String cleanWhen = sanitizeSingleLine(whenToUse).replaceAll("[ \\t]*\u2014[ \\t]*", " - ");
            sb.append(": ")
                    .append(cleanVisual)
                    .append(" - use when: ")
                    .append(cleanWhen);
        } else if (visual != null) {
            String cleanVisual = sanitizeSingleLine(visual).replaceAll("[ \\t]*\u2014[ \\t]*", " - ");
            sb.append(": ").append(cleanVisual);
        } else if (whenToUse != null) {
            String cleanWhen = sanitizeSingleLine(whenToUse).replaceAll("[ \\t]*\u2014[ \\t]*", " - ");
            sb.append(": use when: ").append(cleanWhen);
        }
        return sb.toString();
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.strip();
    }

    private static String sanitizeSingleLine(String text) {
        if (text == null) {
            return "";
        }
        return text.replace('\r', ' ').replace('\n', ' ').strip();
    }

    private static String sanitizeInline(String text) {
        if (text == null) {
            return "";
        }
        return text.replace('\n', ' ').replace("\"", "\\\"");
    }
}
