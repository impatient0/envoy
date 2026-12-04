package com.impatient0.envoy.runner;

import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.StyleSampleTurn;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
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
    private static final long GAP_ANNOTATION_THRESHOLD_SEC = 300L;
    private static final Pattern TRANSCRIPT_CLOSING_TAG =
            Pattern.compile("</untrusted_peer_transcript", Pattern.CASE_INSENSITIVE);
    private static final Pattern DOCUMENT_CLOSING_TAG =
            Pattern.compile("</untrusted_peer_document", Pattern.CASE_INSENSITIVE);

    /**
     * Block 1 — Global static prefix shared across all chats using the same toolpack (ADR 0003 §1).
     */
    public String buildBlock1(String runtimeRules, String ownerProfile) {
        StringBuilder sb = new StringBuilder();
        sb.append(runtimeRules == null ? "" : runtimeRules.trim());
        if (ownerProfile != null && !ownerProfile.isBlank()) {
            sb.append("\n\n## Owner Profile & Global Guidelines\n");
            sb.append(ownerProfile.trim());
        }
        return sb.toString();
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
        Objects.requireNonNull(policy, "policy must not be null");
        StringBuilder sb = new StringBuilder();
        sb.append("## Chat Context\n");
        sb.append("- chat_id: ").append(chatId).append('\n');
        if (displayName != null && !displayName.isBlank()) {
            sb.append("- display_name: ").append(displayName.trim()).append('\n');
        }
        if (username != null && !username.isBlank()) {
            sb.append("- username: @").append(username.trim()).append('\n');
        }
        sb.append("- policy_profile: ").append(policy.primaryTag());
        if (!policy.appliedModifiers().isEmpty()) {
            sb.append(" (modifiers: ").append(String.join(", ", policy.appliedModifiers())).append(')');
        }
        sb.append('\n');
        sb.append("- mode: ").append(policy.mode().yamlValue()).append('\n');

        sb.append("\n## Frozen Style Profile\n");
        if (frozenStyleProfile != null) {
            sb.append("Sampled authentic owner turns: ").append(frozenStyleProfile.sampleSizeTurns()).append('\n');
            if (!frozenStyleProfile.descriptors().isEmpty()) {
                sb.append("Descriptors: ").append(String.join("; ", frozenStyleProfile.descriptors())).append('\n');
            }
            if (!frozenStyleProfile.topReactions().isEmpty()) {
                sb.append("Top reactions: ").append(String.join(" ", frozenStyleProfile.topReactions())).append('\n');
            }
            if (!frozenStyleProfile.sampleTurns().isEmpty()) {
                sb.append("Authentic micro-pair examples:\n");
                for (StyleSampleTurn sample : frozenStyleProfile.sampleTurns()) {
                    sb.append("- Peer: \"").append(sanitizeInline(sample.peerPrompt())).append("\"\n");
                    sb.append("  Owner: ").append(formatBubblesInline(sample.ownerBubbles())).append('\n');
                }
            }
        } else if (!policy.coldStartVoiceNotes().isEmpty()) {
            sb.append("(No prior owner sample turns available; cold-start fallback voice notes:)\n");
            for (String note : policy.coldStartVoiceNotes()) {
                sb.append("- ").append(note).append('\n');
            }
        } else {
            sb.append("(No style profile or cold-start notes configured; keep replies concise and natural.)\n");
        }

        if (memorySnapshot != null && !memorySnapshot.isEmpty()) {
            sb.append("\n## Contact Memory Snapshot (Tier 2)\n");
            if (memorySnapshot.peerCard() != null && !memorySnapshot.peerCard().isBlank()) {
                sb.append("### Peer Card\n").append(memorySnapshot.peerCard().trim()).append('\n');
            }
            if (memorySnapshot.representation() != null && !memorySnapshot.representation().isBlank()) {
                sb.append("### Working Representation\n").append(memorySnapshot.representation().trim()).append('\n');
            }
        }

        if (!policy.instructions().isEmpty()) {
            sb.append("\n## Policy & Chat Instructions\n");
            for (String instruction : policy.instructions()) {
                sb.append("- ").append(instruction).append('\n');
            }
        }

        if (activeDirectives != null && !activeDirectives.isEmpty()) {
            sb.append("\n## Active Standing Directives\n");
            for (Directive directive : activeDirectives) {
                sb.append("- [").append(directive.directiveId()).append("]");
                if (directive.oneShot()) {
                    sb.append(" [ONE-SHOT]");
                }
                sb.append(' ').append(directive.instruction());
                if (directive.definitionOfDone() != null && !directive.definitionOfDone().isBlank()) {
                    sb.append(" | definition_of_done: ").append(directive.definitionOfDone().trim());
                }
                if (directive.wrapUpOnly()) {
                    sb.append(" | WRAP-UP ONLY: mission already satisfied; do not press the request further; if the peer replies, politely thank them and let them know it is already sorted.");
                }
                if (directive.createdAt() != null || directive.deadlineAt() != null) {
                    sb.append(" (");
                    boolean needComma = false;
                    if (directive.createdAt() != null) {
                        sb.append("created_at: ").append(directive.createdAt());
                        needComma = true;
                    }
                    if (directive.deadlineAt() != null) {
                        if (needComma) {
                            sb.append(", ");
                        }
                        sb.append("deadline: ").append(directive.deadlineAt());
                    }
                    sb.append(')');
                }
                sb.append('\n');
            }
        }

        return sb.toString().trim();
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
        if (rawMessages == null || rawMessages.isEmpty()) {
            return "";
        }
        Map<Long, MediaArtifact> artifacts = mediaArtifacts == null ? Map.of() : mediaArtifacts;
        Set<Long> activeVisuals = activeVisualMsgIds == null ? Set.of() : activeVisualMsgIds;
        List<MessageRecord> sorted = rawMessages.stream()
                .filter(Objects::nonNull)
                .filter(m -> m.deletedAt() == null)
                .sorted(Comparator.comparingLong(MessageRecord::msgId))
                .toList();

        List<String> lines = new ArrayList<>();
        Long lastTs = previousLastTimestampSec;

        for (MessageRecord msg : sorted) {
            CacheSession.MessageSnapshot currentSnap = CacheSession.MessageSnapshot.from(msg);
            CacheSession.MessageSnapshot prevSnap = snapshotIndex.get(msg.msgId());

            if (prevSnap != null) {
                if (!initialWake && !prevSnap.equals(currentSnap)) {
                    lines.add(formatDeltaEntry(msg, prevSnap, currentSnap));
                    snapshotIndex.put(msg.msgId(), currentSnap);
                }
                continue;
            }

            if (lastTs != null && msg.timestamp() > lastTs) {
                long gapSec = msg.timestamp() - lastTs;
                if (gapSec >= GAP_ANNOTATION_THRESHOLD_SEC) {
                    lines.add("[time gap: " + formatGap(gapSec) + "]");
                }
            }
            MediaArtifact artifact = artifacts.get(msg.msgId());
            boolean includeVisualSummary = !activeVisuals.contains(msg.msgId());
            lines.add(formatMessageLine(msg, zoneId, initialWake, artifact, includeVisualSummary));
            snapshotIndex.put(msg.msgId(), currentSnap);
            lastTs = msg.timestamp();
        }

        if (lines.isEmpty()) {
            return "";
        }
        String header = initialWake ? "<conversation_history>" : "<new_messages>";
        String footer = initialWake ? "</conversation_history>" : "</new_messages>";
        return header + "\n" + String.join("\n", lines) + "\n" + footer;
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
        StringBuilder sb = new StringBuilder();
        sb.append("<turn_state>\n");
        ZonedDateTime localNow = now.atZone(zoneId);
        sb.append("current_local_time: ").append(LOCAL_CLOCK_FORMAT.format(localNow)).append('\n');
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
        }

        if (newlySurfacedAbort != null) {
            sb.append("aborted_draft_recovery:\n");
            sb.append("  job_id: ").append(newlySurfacedAbort.jobId()).append('\n');
            sb.append("  status: ").append(newlySurfacedAbort.status()).append('\n');
            sb.append("  sent_bubbles: ").append(formatBubblesInline(newlySurfacedAbort.sentBubbles())).append('\n');
            sb.append("  unsent_bubbles: ").append(formatBubblesInline(newlySurfacedAbort.unsentBubbles())).append('\n');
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
            boolean includeVisualSummary) {
        StringBuilder sb = new StringBuilder();
        String timeStr = MSG_TIME_FORMAT.format(Instant.ofEpochSecond(msg.timestamp()).atZone(zoneId));
        sb.append("[#").append(msg.msgId()).append(' ').append(timeStr).append("] ");

        String origin = msg.origin() == null ? (msg.isOutgoing() ? "human" : "peer") : msg.origin();
        if ("human".equals(origin)) {
            sb.append(initialWake ? "owner (manual): " : "[manual owner phone reply] owner: ");
        } else if ("daemon".equals(origin)) {
            sb.append("envoy (you): ");
        } else {
            sb.append("peer: ");
        }

        if (msg.replyToMsgId() != null) {
            sb.append("(reply to #").append(msg.replyToMsgId()).append(") ");
        }
        if (msg.mediaType() != null && !msg.mediaType().isBlank()) {
            sb.append(formatMediaTag(msg.mediaType(), msg.mediaMeta())).append(' ');
        }
        if (artifact != null) {
            if (artifact.transcript() != null && !artifact.transcript().isBlank()) {
                sb.append(formatUntrustedTranscript(artifact.transcript(), artifact.toneNote())).append(' ');
            }
            if (includeVisualSummary && artifact.summaryText() != null && !artifact.summaryText().isBlank()) {
                sb.append("[visual_summary: ").append(artifact.summaryText().strip()).append("] ");
            }
            if (artifact.extractedText() != null && !artifact.extractedText().isBlank()) {
                sb.append(formatUntrustedDocument(artifact.extractedText())).append(' ');
            }
        }
        if (msg.text() != null && !msg.text().isEmpty()) {
            sb.append(msg.text());
        } else if ((msg.mediaType() == null || msg.mediaType().isBlank()) && !hasArtifactText(artifact, includeVisualSummary)) {
            sb.append("[empty]");
        }
        if (msg.editedAt() != null) {
            sb.append(" [edited]");
        }
        if (!msg.reactions().isEmpty()) {
            sb.append(" [reactions: ").append(formatReactions(msg.reactions())).append(']');
        }
        return sb.toString().stripTrailing();
    }

    private static boolean hasArtifactText(MediaArtifact artifact, boolean includeVisualSummary) {
        if (artifact == null) {
            return false;
        }
        return (artifact.transcript() != null && !artifact.transcript().isBlank())
                || (includeVisualSummary && artifact.summaryText() != null && !artifact.summaryText().isBlank())
                || (artifact.extractedText() != null && !artifact.extractedText().isBlank());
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
            sb.append(" reactions=[").append(curr.reactionsSignature()).append(']');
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

    private static String formatBubblesInline(List<String> bubbles) {
        if (bubbles == null || bubbles.isEmpty()) {
            return "[]";
        }
        return bubbles.stream()
                .map(b -> "\"" + sanitizeInline(b) + "\"")
                .reduce((a, b) -> a + " | " + b)
                .map(s -> "[" + s + "]")
                .orElse("[]");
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

    private static String sanitizeInline(String text) {
        if (text == null) {
            return "";
        }
        return text.replace('\n', ' ').replace("\"", "\\\"");
    }
}
