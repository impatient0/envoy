package com.impatient0.envoy.honcho;

import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.state.MediaArtifact;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Maps mirrored {@link MessageRecord} rows into Honcho {@link HonchoApiModels.MessageInput} entries under
 * the deduplicated 3-peer anti-poisoning topology (ADR 0003 §4, ADR 0022 §1–2):
 * {@code origin == "peer"} -> {@code contactPeerId},
 * {@code origin == "human"} -> {@code ownerPeerId},
 * {@code origin == "daemon"} -> {@code envoyPeerId} ({@code observe_me = false, observe_others = false}).
 */
public final class HonchoMessageMapper {

    static final int MAX_CONTENT_CHARS = HttpHonchoClient.MAX_MESSAGE_CONTENT_CHARS;
    private static final String TRUNCATION_SUFFIX = "\n...[truncated]";

    private final HonchoProperties properties;
    private final HonchoPeerIdResolver peerIdResolver;

    public HonchoMessageMapper(HonchoProperties properties, HonchoPeerIdResolver peerIdResolver) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.peerIdResolver = Objects.requireNonNull(peerIdResolver, "peerIdResolver must not be null");
    }

    public Map<String, HonchoApiModels.PeerConfig> threePeerSessionConfig(
            String contactPeerId, boolean contactObserveOthers) {
        String ownerPeerId = peerIdResolver.validateId(properties.getOwnerPeerId(), "ownerPeerId");
        String envoyPeerId = peerIdResolver.validateId(properties.getEnvoyPeerId(), "envoyPeerId");
        String validatedContact = peerIdResolver.validateId(contactPeerId, "contactPeerId");
        assertDistinctPeers(ownerPeerId, envoyPeerId, validatedContact);

        // ADR 0022 §1–2: Deduplicate observers (zero per-chat scopes); observe owner in-chat only for active modes,
        // keep owner(true, false) and envoyPeerId(false, false) to eliminate unread Dream vaults and proxy poisoning.
        Map<String, HonchoApiModels.PeerConfig> peers = new LinkedHashMap<>();
        peers.put(validatedContact, new HonchoApiModels.PeerConfig(true, contactObserveOthers));
        peers.put(ownerPeerId, new HonchoApiModels.PeerConfig(true, false));
        peers.put(envoyPeerId, new HonchoApiModels.PeerConfig(false, false));
        return Map.copyOf(peers);
    }

    public Optional<MappedHonchoMessage> map(
            long chatId, String contactPeerId, MessageRecord msg, MediaArtifact artifact) {
        if (msg == null || msg.deletedAt() != null) {
            return Optional.empty();
        }

        String ownerPeerId = peerIdResolver.validateId(properties.getOwnerPeerId(), "ownerPeerId");
        String envoyPeerId = peerIdResolver.validateId(properties.getEnvoyPeerId(), "envoyPeerId");
        String validatedContact = peerIdResolver.validateId(contactPeerId, "contactPeerId");
        assertDistinctPeers(ownerPeerId, envoyPeerId, validatedContact);

        String origin = resolveOrigin(msg);
        String authorPeerId = switch (origin) {
            case "peer" -> validatedContact;
            case "human" -> ownerPeerId;
            // Fail-safe: daemon and any unknown outgoing origin author under envoyPeerId (observe_me = false).
            default -> envoyPeerId;
        };

        String content = formatContent(msg, artifact);
        if (content.isBlank()) {
            return Optional.empty();
        }
        String boundedContent = truncateContent(content);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("chat_id", chatId);
        metadata.put("msg_id", msg.msgId());
        metadata.put("origin", origin);
        if ("daemon".equals(origin)) {
            metadata.put("acting_for", ownerPeerId);
        }
        if (msg.replyToMsgId() != null) {
            metadata.put("reply_to_msg_id", msg.replyToMsgId());
        }

        Instant messageInstant = msg.timestamp() > 0 ? Instant.ofEpochSecond(msg.timestamp()) : null;
        String createdAt = messageInstant != null ? messageInstant.toString() : null;
        HonchoApiModels.MessageInput input =
                new HonchoApiModels.MessageInput(boundedContent, authorPeerId, metadata, createdAt);
        return Optional.of(new MappedHonchoMessage(msg.msgId(), messageInstant, input));
    }

    private static void assertDistinctPeers(String ownerPeerId, String envoyPeerId, String contactPeerId) {
        // ADR 0022 §2: Fail closed on any peer collision so contact_peer can never alias owner_peer.
        if (contactPeerId.equals(ownerPeerId)) {
            throw new IllegalStateException(
                    "contactPeerId (" + contactPeerId + ") must be distinct from ownerPeerId (" + ownerPeerId + ")");
        }
        if (envoyPeerId.equals(ownerPeerId) || envoyPeerId.equals(contactPeerId)) {
            throw new IllegalStateException(
                    "envoyPeerId (" + envoyPeerId + ") must be distinct from ownerPeerId and contactPeerId");
        }
    }

    private static String resolveOrigin(MessageRecord msg) {
        if (msg.origin() == null || msg.origin().isBlank()) {
            return msg.isOutgoing() ? "human" : "peer";
        }
        String normalized = msg.origin().trim().toLowerCase(Locale.ROOT);
        if ("peer".equals(normalized) || "human".equals(normalized) || "daemon".equals(normalized)) {
            return normalized;
        }
        return msg.isOutgoing() ? "daemon" : "peer";
    }

    private static String formatContent(MessageRecord msg, MediaArtifact artifact) {
        List<String> parts = new ArrayList<>();
        if (msg.mediaType() != null && !msg.mediaType().isBlank()) {
            parts.add(formatMediaTag(msg.mediaType().trim(), msg.mediaMeta()));
        }
        if (artifact != null) {
            if (artifact.transcript() != null && !artifact.transcript().isBlank()) {
                StringBuilder transcript = new StringBuilder("[transcript] ").append(artifact.transcript().strip());
                if (artifact.toneNote() != null && !artifact.toneNote().isBlank()) {
                    transcript.append(" (tone: ").append(artifact.toneNote().strip()).append(')');
                }
                parts.add(transcript.toString());
            } else if (artifact.toneNote() != null && !artifact.toneNote().isBlank()) {
                parts.add("[tone] " + artifact.toneNote().strip());
            }
            if (artifact.summaryText() != null && !artifact.summaryText().isBlank()) {
                parts.add("[media_summary] " + artifact.summaryText().strip());
            }
            if (artifact.extractedText() != null && !artifact.extractedText().isBlank()) {
                parts.add("[extracted_text] " + artifact.extractedText().strip());
            }
        }
        if (msg.text() != null && !msg.text().isBlank()) {
            parts.add(msg.text().strip());
        }
        return String.join("\n", parts);
    }

    private static String formatMediaTag(String mediaType, MediaMetadata meta) {
        StringBuilder sb = new StringBuilder("[media: ").append(mediaType);
        if (meta != null) {
            if (meta.durationSec() != null) {
                sb.append(' ').append(Math.round(meta.durationSec())).append('s');
            }
            if (meta.stickerEmoji() != null && !meta.stickerEmoji().isBlank()) {
                sb.append(' ').append(meta.stickerEmoji().strip());
            }
            if (meta.fileName() != null && !meta.fileName().isBlank()) {
                sb.append(" \"").append(meta.fileName().replace('\n', ' ').strip()).append('"');
            }
        }
        sb.append(']');
        return sb.toString();
    }

    private static String truncateContent(String content) {
        if (content.length() <= MAX_CONTENT_CHARS) {
            return content;
        }
        int keep = MAX_CONTENT_CHARS - TRUNCATION_SUFFIX.length();
        return content.substring(0, keep) + TRUNCATION_SUFFIX;
    }

    public record MappedHonchoMessage(
            long msgId,
            Instant messageInstant,
            HonchoApiModels.MessageInput input) {}
}
