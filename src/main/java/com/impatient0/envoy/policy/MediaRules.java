package com.impatient0.envoy.policy;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Per-policy metadata-first media rules and caps (ADR 0004 §2).
 */
public record MediaRules(
        MediaAction unknownMediaAction,
        MediaRule photo,
        MediaRule voice,
        MediaRule audio,
        MediaRule videoNote,
        MediaRule video,
        MediaRule gif,
        StickerRule sticker,
        DocumentRule document) {

    /**
     * Hard-blocked archive and executable extensions that must never be auto-processed regardless of YAML config.
     */
    public static final Set<String> DANGEROUS_EXTENSIONS = Set.of(
            ".exe", ".msi", ".bat", ".cmd", ".sh", ".bash", ".ps1", ".vbs", ".js", ".jar", ".apk", ".ipa", ".dmg",
            ".iso", ".bin", ".dll", ".so", ".dylib", ".deb", ".rpm", ".appimage", ".zip", ".rar", ".7z", ".tar",
            ".gz", ".tgz", ".bz2", ".xz", ".zst", ".cab", ".scr", ".com", ".pif");

    public static final Set<String> DANGEROUS_MIME_TYPES = Set.of(
            "application/zip",
            "application/x-zip-compressed",
            "application/x-rar-compressed",
            "application/vnd.rar",
            "application/x-7z-compressed",
            "application/x-tar",
            "application/gzip",
            "application/x-gzip",
            "application/x-bzip2",
            "application/x-xz",
            "application/x-msdownload",
            "application/x-dosexec",
            "application/x-executable",
            "application/x-sharedlib",
            "application/x-sh",
            "application/x-shellscript",
            "application/java-archive",
            "application/vnd.android.package-archive",
            "application/x-apple-diskimage",
            "application/x-iso9660-image");

    public MediaRules {
        Objects.requireNonNull(unknownMediaAction, "unknownMediaAction must not be null");
        Objects.requireNonNull(photo, "photo rule must not be null");
        Objects.requireNonNull(voice, "voice rule must not be null");
        Objects.requireNonNull(audio, "audio rule must not be null");
        Objects.requireNonNull(videoNote, "videoNote rule must not be null");
        Objects.requireNonNull(video, "video rule must not be null");
        Objects.requireNonNull(gif, "gif rule must not be null");
        Objects.requireNonNull(sticker, "sticker rule must not be null");
        Objects.requireNonNull(document, "document rule must not be null");
    }

    public MediaRules applyPatch(Patch patch) {
        if (patch == null) {
            return this;
        }
        return new MediaRules(
                patch.unknownMediaAction() != null ? patch.unknownMediaAction() : unknownMediaAction,
                photo.applyPatch(patch.photo()),
                voice.applyPatch(patch.voice()),
                audio.applyPatch(patch.audio()),
                videoNote.applyPatch(patch.videoNote()),
                video.applyPatch(patch.video()),
                gif.applyPatch(patch.gif()),
                sticker.applyPatch(patch.sticker()),
                document.applyPatch(patch.document()));
    }

    public record MediaRule(
            MediaAction action,
            Integer maxDurationSec,
            Long maxSizeBytes,
            MediaAction exceedAction) {

        public MediaRule {
            Objects.requireNonNull(action, "media_rule.action must not be null");
            Objects.requireNonNull(exceedAction, "media_rule.exceed_action must not be null");
            if (maxDurationSec != null && maxDurationSec < 0) {
                throw new PolicyValidationException("media_rule.max_duration_sec must not be negative");
            }
            if (maxSizeBytes != null && maxSizeBytes < 0) {
                throw new PolicyValidationException("media_rule.max_size_bytes must not be negative");
            }
        }

        public MediaRule applyPatch(MediaRulePatch patch) {
            if (patch == null) {
                return this;
            }
            return new MediaRule(
                    patch.action() != null ? patch.action() : action,
                    patch.maxDurationSec() != null ? patch.maxDurationSec() : maxDurationSec,
                    patch.maxSizeBytes() != null ? patch.maxSizeBytes() : maxSizeBytes,
                    patch.exceedAction() != null ? patch.exceedAction() : exceedAction);
        }
    }

    public record MediaRulePatch(
            MediaAction action,
            Integer maxDurationSec,
            Long maxSizeBytes,
            MediaAction exceedAction) {}

    public record StickerRule(
            MediaAction staticAction,
            MediaAction animatedAction,
            Long maxSizeBytes,
            MediaAction exceedAction) {

        public StickerRule {
            Objects.requireNonNull(staticAction, "sticker.static_action must not be null");
            Objects.requireNonNull(animatedAction, "sticker.animated_action must not be null");
            Objects.requireNonNull(exceedAction, "sticker.exceed_action must not be null");
            if (maxSizeBytes != null && maxSizeBytes < 0) {
                throw new PolicyValidationException("sticker.max_size_bytes must not be negative");
            }
        }

        public StickerRule applyPatch(StickerRulePatch patch) {
            if (patch == null) {
                return this;
            }
            return new StickerRule(
                    patch.staticAction() != null ? patch.staticAction() : staticAction,
                    patch.animatedAction() != null ? patch.animatedAction() : animatedAction,
                    patch.maxSizeBytes() != null ? patch.maxSizeBytes() : maxSizeBytes,
                    patch.exceedAction() != null ? patch.exceedAction() : exceedAction);
        }
    }

    public record StickerRulePatch(
            MediaAction staticAction,
            MediaAction animatedAction,
            Long maxSizeBytes,
            MediaAction exceedAction) {}

    public record DocumentRule(
            MediaAction action,
            Long maxSizeBytes,
            List<String> allowedExtensions,
            List<String> allowedMimeTypes,
            MediaAction exceedAction,
            MediaAction disallowedAction) {

        public DocumentRule {
            Objects.requireNonNull(action, "document.action must not be null");
            Objects.requireNonNull(allowedExtensions, "document.allowed_extensions must not be null");
            Objects.requireNonNull(allowedMimeTypes, "document.allowed_mime_types must not be null");
            Objects.requireNonNull(exceedAction, "document.exceed_action must not be null");
            Objects.requireNonNull(disallowedAction, "document.disallowed_action must not be null");
            if (maxSizeBytes != null && maxSizeBytes < 0) {
                throw new PolicyValidationException("document.max_size_bytes must not be negative");
            }
            allowedExtensions = normalizeExtensions(allowedExtensions);
            allowedMimeTypes = normalizeMimeTypes(allowedMimeTypes);
        }

        public DocumentRule applyPatch(DocumentRulePatch patch) {
            if (patch == null) {
                return this;
            }
            return new DocumentRule(
                    patch.action() != null ? patch.action() : action,
                    patch.maxSizeBytes() != null ? patch.maxSizeBytes() : maxSizeBytes,
                    patch.allowedExtensions() != null ? patch.allowedExtensions() : allowedExtensions,
                    patch.allowedMimeTypes() != null ? patch.allowedMimeTypes() : allowedMimeTypes,
                    patch.exceedAction() != null ? patch.exceedAction() : exceedAction,
                    patch.disallowedAction() != null ? patch.disallowedAction() : disallowedAction);
        }

        private static List<String> normalizeExtensions(List<String> extensions) {
            return extensions.stream()
                    .map(ext -> {
                        if (ext == null || ext.isBlank()) {
                            throw new PolicyValidationException("document.allowed_extensions must not contain blank entries");
                        }
                        String normalized = ext.trim().toLowerCase(Locale.ROOT);
                        if (!normalized.startsWith(".")) {
                            normalized = "." + normalized;
                        }
                        if (DANGEROUS_EXTENSIONS.contains(normalized)) {
                            throw new PolicyValidationException(
                                    "document.allowed_extensions must not allow dangerous extension: " + normalized);
                        }
                        return normalized;
                    })
                    .distinct()
                    .toList();
        }

        private static List<String> normalizeMimeTypes(List<String> mimeTypes) {
            return mimeTypes.stream()
                    .map(mime -> {
                        if (mime == null || mime.isBlank()) {
                            throw new PolicyValidationException("document.allowed_mime_types must not contain blank entries");
                        }
                        String normalized = mime.trim().toLowerCase(Locale.ROOT);
                        if (DANGEROUS_MIME_TYPES.contains(normalized)) {
                            throw new PolicyValidationException(
                                    "document.allowed_mime_types must not allow dangerous MIME type: " + normalized);
                        }
                        return normalized;
                    })
                    .distinct()
                    .toList();
        }
    }

    public record DocumentRulePatch(
            MediaAction action,
            Long maxSizeBytes,
            List<String> allowedExtensions,
            List<String> allowedMimeTypes,
            MediaAction exceedAction,
            MediaAction disallowedAction) {}

    public record Patch(
            MediaAction unknownMediaAction,
            MediaRulePatch photo,
            MediaRulePatch voice,
            MediaRulePatch audio,
            MediaRulePatch videoNote,
            MediaRulePatch video,
            MediaRulePatch gif,
            StickerRulePatch sticker,
            DocumentRulePatch document) {}
}
