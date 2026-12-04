package com.impatient0.envoy.policy;

import java.util.Locale;
import java.util.Objects;

/**
 * Evaluates incoming attachments strictly on metadata before calling {@code GET /media/dialog/{msg_id}} (ADR 0004 §2).
 */
public final class MediaPolicyEvaluator {

    private static final String GENERIC_OCTET_STREAM = "application/octet-stream";

    public MediaEvaluation evaluate(ResolvedPolicy policy, MediaMetadata metadata) {
        Objects.requireNonNull(policy, "policy must not be null");
        if (policy.mode() == PolicyMode.IGNORE) {
            return new MediaEvaluation(MediaAction.IGNORE, MediaRoute.NONE, "policy mode is ignore");
        }
        if (metadata == null || metadata.mediaType() == null || metadata.mediaType().isBlank()) {
            return new MediaEvaluation(MediaAction.IGNORE, MediaRoute.NONE, "missing media_type");
        }
        if ((metadata.durationSec() != null && metadata.durationSec() < 0.0)
                || (metadata.sizeBytes() != null && metadata.sizeBytes() < 0L)) {
            return new MediaEvaluation(MediaAction.ESCALATE, MediaRoute.NONE, "negative media metadata");
        }

        MediaRules rules = policy.mediaRules();
        String mediaType = metadata.mediaType().trim().toLowerCase(Locale.ROOT);
        return switch (mediaType) {
            case "photo" -> evaluatePhoto(rules.photo(), metadata);
            case "sticker" -> evaluateSticker(rules.sticker(), metadata);
            case "voice" -> evaluateAudioLike(rules.voice(), metadata, "voice");
            case "audio" -> evaluateAudioLike(rules.audio(), metadata, "audio");
            case "video_note" -> evaluateVideoNote(rules.videoNote(), metadata);
            case "video" -> evaluateVideoLike(rules.video(), metadata, "video");
            case "gif" -> evaluateVideoLike(rules.gif(), metadata, "gif");
            case "document" -> evaluateDocument(rules.document(), metadata);
            default -> new MediaEvaluation(
                    rules.unknownMediaAction(), MediaRoute.NONE, "unsupported media_type: " + mediaType);
        };
    }

    private MediaEvaluation evaluatePhoto(MediaRules.MediaRule rule, MediaMetadata metadata) {
        if (rule.action() != MediaAction.PROCESS) {
            return new MediaEvaluation(rule.action(), MediaRoute.NONE, "photo disabled by policy");
        }
        if (exceedsSize(metadata.sizeBytes(), rule.maxSizeBytes())) {
            return new MediaEvaluation(rule.exceedAction(), MediaRoute.NONE, "photo exceeds max_size_bytes");
        }
        return new MediaEvaluation(MediaAction.PROCESS, MediaRoute.STATIC_IMAGE_VISION, "photo within policy caps");
    }

    private MediaEvaluation evaluateSticker(MediaRules.StickerRule rule, MediaMetadata metadata) {
        if (isAnimatedSticker(metadata.mimeType(), metadata.fileName())) {
            // ADR 0004 §2: .tgs/.webm animated stickers never route to static image vision.
            if (rule.animatedAction() != MediaAction.PROCESS) {
                return new MediaEvaluation(rule.animatedAction(), MediaRoute.NONE, "animated sticker disabled by policy");
            }
            if (exceedsSize(metadata.sizeBytes(), rule.maxSizeBytes())) {
                return new MediaEvaluation(rule.exceedAction(), MediaRoute.NONE, "animated sticker exceeds max_size_bytes");
            }
            return new MediaEvaluation(
                    MediaAction.PROCESS, MediaRoute.STICKER_EMOJI_ONLY, "animated sticker uses sticker_emoji");
        }
        if (rule.staticAction() != MediaAction.PROCESS) {
            return new MediaEvaluation(rule.staticAction(), MediaRoute.NONE, "static sticker disabled by policy");
        }
        if (exceedsSize(metadata.sizeBytes(), rule.maxSizeBytes())) {
            return new MediaEvaluation(rule.exceedAction(), MediaRoute.NONE, "static sticker exceeds max_size_bytes");
        }
        return new MediaEvaluation(MediaAction.PROCESS, MediaRoute.STATIC_IMAGE_VISION, "static sticker within caps");
    }

    private MediaEvaluation evaluateAudioLike(MediaRules.MediaRule rule, MediaMetadata metadata, String label) {
        if (rule.action() != MediaAction.PROCESS) {
            return new MediaEvaluation(rule.action(), MediaRoute.NONE, label + " disabled by policy");
        }
        if (exceedsDuration(metadata.durationSec(), rule.maxDurationSec())) {
            return new MediaEvaluation(rule.exceedAction(), MediaRoute.NONE, label + " exceeds max_duration_sec");
        }
        if (exceedsSize(metadata.sizeBytes(), rule.maxSizeBytes())) {
            return new MediaEvaluation(rule.exceedAction(), MediaRoute.NONE, label + " exceeds max_size_bytes");
        }
        return new MediaEvaluation(MediaAction.PROCESS, MediaRoute.AUDIO_STT, label + " within policy caps");
    }

    private MediaEvaluation evaluateVideoNote(MediaRules.MediaRule rule, MediaMetadata metadata) {
        if (rule.action() != MediaAction.PROCESS) {
            MediaRoute route = rule.action() == MediaAction.ESCALATE
                    ? MediaRoute.ESCALATION_THUMBNAIL
                    : MediaRoute.NONE;
            return new MediaEvaluation(rule.action(), route, "video_note disabled by policy");
        }
        if (exceedsDuration(metadata.durationSec(), rule.maxDurationSec())
                || exceedsSize(metadata.sizeBytes(), rule.maxSizeBytes())) {
            MediaRoute route = rule.exceedAction() == MediaAction.ESCALATE
                    ? MediaRoute.ESCALATION_THUMBNAIL
                    : MediaRoute.NONE;
            return new MediaEvaluation(rule.exceedAction(), route, "video_note exceeds policy caps");
        }
        return new MediaEvaluation(MediaAction.PROCESS, MediaRoute.AUDIO_STT, "video_note extracted for STT");
    }

    private MediaEvaluation evaluateVideoLike(MediaRules.MediaRule rule, MediaMetadata metadata, String label) {
        if (rule.action() != MediaAction.PROCESS) {
            MediaRoute route = rule.action() == MediaAction.ESCALATE
                    ? MediaRoute.ESCALATION_THUMBNAIL
                    : MediaRoute.NONE;
            return new MediaEvaluation(rule.action(), route, label + " disabled by policy");
        }
        if (exceedsDuration(metadata.durationSec(), rule.maxDurationSec())
                || exceedsSize(metadata.sizeBytes(), rule.maxSizeBytes())) {
            MediaRoute route = rule.exceedAction() == MediaAction.ESCALATE
                    ? MediaRoute.ESCALATION_THUMBNAIL
                    : MediaRoute.NONE;
            return new MediaEvaluation(rule.exceedAction(), route, label + " exceeds policy caps");
        }
        return new MediaEvaluation(MediaAction.PROCESS, MediaRoute.VIDEO_KEYFRAMES, label + " within policy caps");
    }

    private MediaEvaluation evaluateDocument(MediaRules.DocumentRule rule, MediaMetadata metadata) {
        String extension = extractExtension(metadata.fileName());
        String baseMime = extractBaseMime(metadata.mimeType());
        MediaAction failClosedAction =
                rule.disallowedAction() == MediaAction.PROCESS ? MediaAction.ESCALATE : rule.disallowedAction();

        // Fail closed on dangerous archives/executables before checking allowlist or policy action (ADR 0004 §2).
        if ((!extension.isEmpty() && MediaRules.DANGEROUS_EXTENSIONS.contains(extension))
                || (!baseMime.isEmpty() && MediaRules.DANGEROUS_MIME_TYPES.contains(baseMime))) {
            return new MediaEvaluation(
                    failClosedAction, MediaRoute.NONE, "dangerous archive or executable document rejected");
        }

        if (rule.action() != MediaAction.PROCESS) {
            return new MediaEvaluation(rule.action(), MediaRoute.NONE, "document disabled by policy");
        }

        boolean hasExtension = !extension.isEmpty();
        boolean hasMime = !baseMime.isEmpty();
        if (!hasExtension && !hasMime) {
            return new MediaEvaluation(failClosedAction, MediaRoute.NONE, "document missing extension and mime_type");
        }
        if (hasExtension && !rule.allowedExtensions().contains(extension)) {
            return new MediaEvaluation(
                    failClosedAction, MediaRoute.NONE, "document extension not allowlisted: " + extension);
        }
        if (hasMime && !GENERIC_OCTET_STREAM.equals(baseMime) && !rule.allowedMimeTypes().contains(baseMime)) {
            return new MediaEvaluation(
                    failClosedAction, MediaRoute.NONE, "document mime_type not allowlisted: " + baseMime);
        }
        if (!hasExtension && GENERIC_OCTET_STREAM.equals(baseMime)) {
            return new MediaEvaluation(
                    failClosedAction, MediaRoute.NONE, "document has generic mime_type without extension");
        }

        if (exceedsSize(metadata.sizeBytes(), rule.maxSizeBytes())) {
            return new MediaEvaluation(rule.exceedAction(), MediaRoute.NONE, "document exceeds max_size_bytes");
        }
        return new MediaEvaluation(MediaAction.PROCESS, MediaRoute.DOCUMENT_TEXT, "document within allowlist and caps");
    }

    private static boolean isAnimatedSticker(String mimeType, String fileName) {
        String baseMime = extractBaseMime(mimeType);
        if ("application/x-tgsticker".equals(baseMime)
                || "application/x-bad-tgsticker".equals(baseMime)
                || "video/webm".equals(baseMime)) {
            return true;
        }
        String ext = extractExtension(fileName);
        return ".tgs".equals(ext) || ".webm".equals(ext);
    }

    private static boolean exceedsDuration(Double durationSec, Integer maxDurationSec) {
        return durationSec != null && maxDurationSec != null && durationSec > maxDurationSec;
    }

    private static boolean exceedsSize(Long sizeBytes, Long maxSizeBytes) {
        return sizeBytes != null && maxSizeBytes != null && sizeBytes > maxSizeBytes;
    }

    private static String extractExtension(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "";
        }
        String trimmed = fileName.trim().toLowerCase(Locale.ROOT);
        int lastSlash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String baseName = lastSlash >= 0 ? trimmed.substring(lastSlash + 1) : trimmed;
        int dot = baseName.lastIndexOf('.');
        if (dot < 0 || dot == baseName.length() - 1) {
            return "";
        }
        return baseName.substring(dot);
    }

    private static String extractBaseMime(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            return "";
        }
        String lower = mimeType.trim().toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        return (semi >= 0 ? lower.substring(0, semi) : lower).trim();
    }
}
