package com.impatient0.envoy.media;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.policy.MediaAction;
import com.impatient0.envoy.policy.MediaEvaluation;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.MediaRoute;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.EscalationRequest;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.webhook.HermesWebhookEvent;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Orchestrates Envoy's M4.1b metadata-first media gate, authenticated download, STT/ffmpeg/document
 * processing, SQLite {@code media_artifacts} cache lookup/population, async context-aware vision
 * summaries, and pre-LLM / Soft-Stall escalation pre-flight (ADR 0003 §1, ADR 0004 §2, §4).
 */
public class InboundMediaPipeline {

    private static final Logger log = LoggerFactory.getLogger(InboundMediaPipeline.class);

    private final MediaPolicyEvaluator mediaPolicyEvaluator;
    private final TgCadenceMediaClient mediaClient;
    private final SpeechToTextClient speechToTextClient;
    private final VideoMediaProcessor videoMediaProcessor;
    private final PeerDocumentExtractor peerDocumentExtractor;
    private final ImageSummaryService imageSummaryService;
    private final MediaArtifactRepository mediaArtifactRepository;
    private final MediaProperties mediaProperties;
    private final Clock clock;

    public InboundMediaPipeline(
            MediaPolicyEvaluator mediaPolicyEvaluator,
            TgCadenceMediaClient mediaClient,
            SpeechToTextClient speechToTextClient,
            VideoMediaProcessor videoMediaProcessor,
            PeerDocumentExtractor peerDocumentExtractor,
            ImageSummaryService imageSummaryService,
            MediaArtifactRepository mediaArtifactRepository,
            MediaProperties mediaProperties,
            Clock clock) {
        this.mediaPolicyEvaluator =
                Objects.requireNonNull(mediaPolicyEvaluator, "mediaPolicyEvaluator must not be null");
        this.mediaClient = mediaClient;
        this.speechToTextClient = speechToTextClient;
        this.videoMediaProcessor = videoMediaProcessor;
        this.peerDocumentExtractor = peerDocumentExtractor;
        this.imageSummaryService = imageSummaryService;
        this.mediaArtifactRepository = mediaArtifactRepository;
        this.mediaProperties = Objects.requireNonNull(mediaProperties, "mediaProperties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Metadata-only fallback instance used when legacy {@code DialogTurnRunner} constructors omit
     * binary media dependencies.
     */
    public static InboundMediaPipeline metadataOnly(
            MediaPolicyEvaluator evaluator, MediaProperties properties, Clock clock) {
        return new InboundMediaPipeline(
                evaluator, null, null, null, null, null, null, properties, clock);
    }

    public TurnMediaPlan processTurnMedia(TurnMediaInput input) throws InterruptedException {
        Objects.requireNonNull(input, "input must not be null");
        if (input.activePeerMessages().isEmpty()) {
            return TurnMediaPlan.empty();
        }

        List<MessageRecord> mediaMessages = input.activePeerMessages().stream()
                .filter(Objects::nonNull)
                .filter(m -> m.mediaType() != null && !m.mediaType().isBlank())
                .sorted(Comparator.comparingLong(MessageRecord::msgId))
                .toList();
        if (mediaMessages.isEmpty()) {
            return TurnMediaPlan.empty();
        }

        // Pass 1 (strictly metadata-only before downloading ANY attachment bytes, ADR 0004 §2).
        List<EvaluatedAttachment> evaluated = new ArrayList<>(mediaMessages.size());
        boolean canPromptSoftStall = (input.unreadCount() == 0 || input.recentlyInChat())
                && input.policy().mode() == PolicyMode.AUTONOMOUS;

        for (MessageRecord msg : mediaMessages) {
            MediaEvaluation eval = evaluateWithVisionGate(input.policy(), msg, input.supportsVision());
            evaluated.add(new EvaluatedAttachment(msg, eval));

            if (eval.action() == MediaAction.ESCALATE) {
                if (isDangerousOrDisallowed(eval.reason())) {
                    // Never download dangerous/disallowed attachments; short-circuit into Mode 1 Silent Escalation.
                    String reasonSlug = eval.reason().contains("dangerous") ? "dangerous_media" : "disallowed_media";
                    return TurnMediaPlan.preLlm(new PreLlmEscalation(
                            reasonSlug,
                            buildEscalationSummary(msg, eval),
                            null));
                }
                if (!canPromptSoftStall) {
                    String canonicalReason = mapBenignReason(msg.mediaType(), eval.reason());
                    HermesWebhookEvent.MediaThumbnail thumbnail =
                            eval.route() == MediaRoute.ESCALATION_THUMBNAIL
                                    ? fetchThumbnailSafely(input.dialogMcpUrl(), input.dialogMcpToken(), msg.msgId())
                                    : null;
                    return TurnMediaPlan.preLlm(new PreLlmEscalation(
                            canonicalReason,
                            buildEscalationSummary(msg, eval),
                            thumbnail));
                }
            }
        }

        // Pass 2: process allowed attachments and assemble Soft-Stall / decline cues.
        Map<Long, MediaArtifact> turnArtifacts = new LinkedHashMap<>();
        Map<Long, List<LlmContentPart.ImagePart>> activeImagePartsByMsgId = new LinkedHashMap<>();
        Set<Long> activeVisualMsgIds = new LinkedHashSet<>();
        List<String> mediaGateNotices = new ArrayList<>();
        PendingSoftStallEscalation pendingEscalation = null;

        for (EvaluatedAttachment item : evaluated) {
            MessageRecord msg = item.message();
            MediaEvaluation eval = item.evaluation();

            switch (eval.action()) {
                case IGNORE -> {
                    // Metadata-only ignore: never download.
                }
                case DECLINE_NATURALLY -> mediaGateNotices.add(formatDeclineNotice(msg, eval.reason()));
                case ESCALATE -> {
                    String canonicalReason = mapBenignReason(msg.mediaType(), eval.reason());
                    HermesWebhookEvent.MediaThumbnail thumbnail =
                            eval.route() == MediaRoute.ESCALATION_THUMBNAIL
                                    ? fetchThumbnailSafely(input.dialogMcpUrl(), input.dialogMcpToken(), msg.msgId())
                                    : null;
                    pendingEscalation = new PendingSoftStallEscalation(
                            canonicalReason, buildEscalationSummary(msg, eval), thumbnail);
                    mediaGateNotices.add(formatSoftStallEscalateCue(msg, canonicalReason, eval.reason()));
                }
                case PROCESS -> {
                    PreLlmEscalation runtimeShortCircuit = processAllowedAttachment(
                            input,
                            msg,
                            eval,
                            canPromptSoftStall,
                            turnArtifacts,
                            activeImagePartsByMsgId,
                            activeVisualMsgIds,
                            mediaGateNotices);
                    if (runtimeShortCircuit != null) {
                        return TurnMediaPlan.preLlm(runtimeShortCircuit);
                    }
                }
            }
        }

        return new TurnMediaPlan(
                null,
                pendingEscalation,
                turnArtifacts,
                activeImagePartsByMsgId,
                activeVisualMsgIds,
                mediaGateNotices);
    }

    private PreLlmEscalation processAllowedAttachment(
            TurnMediaInput input,
            MessageRecord msg,
            MediaEvaluation eval,
            boolean canPromptSoftStall,
            Map<Long, MediaArtifact> turnArtifacts,
            Map<Long, List<LlmContentPart.ImagePart>> activeImagePartsByMsgId,
            Set<Long> activeVisualMsgIds,
            List<String> mediaGateNotices)
            throws InterruptedException {
        long chatId = input.chatId();
        long msgId = msg.msgId();

        switch (eval.route()) {
            case STICKER_EMOJI_ONLY -> {
                // Animated .tgs/.webm stickers never download bytes; PromptAssembler renders sticker_emoji metadata.
                return null;
            }
            case AUDIO_STT -> {
                Optional<MediaArtifact> cached = findCachedArtifact(chatId, msgId);
                if (cached.isPresent() && isNonBlank(cached.get().transcript())) {
                    turnArtifacts.put(msgId, cached.get());
                    return null;
                }
                if (mediaClient == null || speechToTextClient == null) {
                    return null;
                }
                TgCadenceMediaClient.DownloadedMedia downloaded;
                try {
                    downloaded = mediaClient.download(input.dialogMcpUrl(), input.dialogMcpToken(), msgId, false);
                } catch (TgCadenceMediaClient.MediaDownloadException ex) {
                    return handleDownloadFailure(input, msg, ex, canPromptSoftStall, mediaGateNotices);
                }

                byte[] audioBytes;
                String audioFormat;
                if ("video_note".equalsIgnoreCase(msg.mediaType())) {
                    if (videoMediaProcessor == null) {
                        mediaGateNotices.add("[media_note: msg_id=" + msgId + " video_note processor unavailable]");
                        return null;
                    }
                    String ext = inferExtension(
                            firstNonBlank(downloaded.fileName(), metaFileName(msg)),
                            firstNonBlank(downloaded.mimeType(), metaMimeType(msg)),
                            ".mp4");
                    Optional<VideoMediaProcessor.ExtractedAudio> extracted =
                            extractAudioSafely(msgId, downloaded.bytes(), ext);
                    if (extracted.isEmpty()) {
                        mediaGateNotices.add("[media_note: msg_id=" + msgId + " video_note contains no audio track]");
                        return null;
                    }
                    audioBytes = extracted.get().bytes();
                    audioFormat = extracted.get().format();
                } else {
                    audioBytes = downloaded.bytes();
                    audioFormat = inferAudioFormat(
                            firstNonBlank(downloaded.mimeType(), metaMimeType(msg)),
                            firstNonBlank(downloaded.fileName(), metaFileName(msg)));
                }

                transcribeAndPersist(chatId, msg, downloaded.mimeType(), audioBytes, audioFormat, input.policy(), turnArtifacts, mediaGateNotices);
                return null;
            }
            case DOCUMENT_TEXT -> {
                Optional<MediaArtifact> cached = findCachedArtifact(chatId, msgId);
                if (cached.isPresent() && isNonBlank(cached.get().extractedText())) {
                    turnArtifacts.put(msgId, cached.get());
                    return null;
                }
                if (mediaClient == null || peerDocumentExtractor == null) {
                    return null;
                }
                TgCadenceMediaClient.DownloadedMedia downloaded;
                try {
                    downloaded = mediaClient.download(input.dialogMcpUrl(), input.dialogMcpToken(), msgId, false);
                } catch (TgCadenceMediaClient.MediaDownloadException ex) {
                    return handleDownloadFailure(input, msg, ex, canPromptSoftStall, mediaGateNotices);
                }

                String fileName = firstNonBlank(downloaded.fileName(), metaFileName(msg));
                String mimeType = firstNonBlank(downloaded.mimeType(), metaMimeType(msg));
                if (!peerDocumentExtractor.supports(fileName, mimeType)) {
                    if (!canPromptSoftStall) {
                        return new PreLlmEscalation("disallowed_media", "Unsupported peer document format: " + fileName, null);
                    }
                    mediaGateNotices.add(formatDeclineNotice(
                            msg, "document format cannot be extracted safely"));
                    return null;
                }

                try {
                    PeerDocumentExtractor.PeerDocumentExtraction extraction =
                            peerDocumentExtractor.extract(downloaded.bytes(), fileName, mimeType);
                    MediaArtifact artifact = upsertArtifact(
                            chatId,
                            msg,
                            mimeType,
                            null,
                            null,
                            null,
                            extraction.framedContent(),
                            "peer_document_extractor");
                    turnArtifacts.put(msgId, artifact);
                } catch (IllegalArgumentException ex) {
                    log.warn("Rejected peer document for chat_id={} msg_id={}: {}", chatId, msgId, ex.getMessage());
                    return new PreLlmEscalation("disallowed_media", ex.getMessage(), null);
                } catch (IOException ex) {
                    log.warn("Failed to extract peer document for chat_id={} msg_id={}: {}", chatId, msgId, ex.getMessage());
                    mediaGateNotices.add("[media_note: msg_id=" + msgId + " document extraction failed]");
                }
                return null;
            }
            case STATIC_IMAGE_VISION -> {
                if (mediaClient == null) {
                    return null;
                }
                TgCadenceMediaClient.DownloadedMedia downloaded;
                try {
                    downloaded = mediaClient.download(input.dialogMcpUrl(), input.dialogMcpToken(), msgId, false);
                } catch (TgCadenceMediaClient.MediaDownloadException ex) {
                    return handleDownloadFailure(input, msg, ex, canPromptSoftStall, mediaGateNotices);
                }
                if (downloaded.bytes().length == 0) {
                    return null;
                }
                String imageMime = normalizeImageMime(
                        firstNonBlank(downloaded.mimeType(), metaMimeType(msg)), msg.mediaType());
                LlmContentPart.ImagePart imagePart = new LlmContentPart.ImagePart(
                        imageMime, Base64.getEncoder().encodeToString(downloaded.bytes()));
                List<LlmContentPart.ImagePart> images = List.of(imagePart);
                activeImagePartsByMsgId.put(msgId, images);
                activeVisualMsgIds.add(msgId);
                triggerAsyncVisionSummary(input, msg, imageMime, images);
                return null;
            }
            case VIDEO_KEYFRAMES -> {
                if (mediaClient == null || videoMediaProcessor == null) {
                    return null;
                }
                TgCadenceMediaClient.DownloadedMedia downloaded;
                try {
                    downloaded = mediaClient.download(input.dialogMcpUrl(), input.dialogMcpToken(), msgId, false);
                } catch (TgCadenceMediaClient.MediaDownloadException ex) {
                    return handleDownloadFailure(input, msg, ex, canPromptSoftStall, mediaGateNotices);
                }
                String ext = inferExtension(
                        firstNonBlank(downloaded.fileName(), metaFileName(msg)),
                        firstNonBlank(downloaded.mimeType(), metaMimeType(msg)),
                        ".mp4");

                // Extract and transcribe audio track for videos (skipping gracefully on silent clips/gifs).
                if ("video".equalsIgnoreCase(msg.mediaType()) && speechToTextClient != null) {
                    Optional<MediaArtifact> cached = findCachedArtifact(chatId, msgId);
                    if (cached.isPresent() && isNonBlank(cached.get().transcript())) {
                        turnArtifacts.put(msgId, cached.get());
                    } else {
                        Optional<VideoMediaProcessor.ExtractedAudio> audio =
                                extractAudioSafely(msgId, downloaded.bytes(), ext);
                        if (audio.isPresent()) {
                            transcribeAndPersist(
                                    chatId,
                                    msg,
                                    downloaded.mimeType(),
                                    audio.get().bytes(),
                                    audio.get().format(),
                                    input.policy(),
                                    turnArtifacts,
                                    mediaGateNotices);
                        }
                    }
                }

                Double durationSec = msg.mediaMeta() != null ? msg.mediaMeta().durationSec() : null;
                List<byte[]> rawFrames;
                try {
                    rawFrames = videoMediaProcessor.extractKeyframes(downloaded.bytes(), ext, durationSec);
                } catch (VideoMediaProcessor.MediaProcessingException ex) {
                    log.warn("Keyframe extraction failed for chat_id={} msg_id={}: {}", chatId, msgId, ex.getMessage());
                    mediaGateNotices.add("[media_note: msg_id=" + msgId + " video keyframes unavailable]");
                    return null;
                }
                if (!rawFrames.isEmpty()) {
                    List<LlmContentPart.ImagePart> frameParts = rawFrames.stream()
                            .map(bytes -> new LlmContentPart.ImagePart(
                                    "image/jpeg", Base64.getEncoder().encodeToString(bytes)))
                            .toList();
                    activeImagePartsByMsgId.put(msgId, frameParts);
                    activeVisualMsgIds.add(msgId);
                    triggerAsyncVisionSummary(input, msg, "image/jpeg", frameParts);
                }
                return null;
            }
            case NONE, ESCALATION_THUMBNAIL -> {
                return null;
            }
        }
        return null;
    }

    private Optional<VideoMediaProcessor.ExtractedAudio> extractAudioSafely(
            long msgId, byte[] mediaBytes, String ext) throws InterruptedException {
        try {
            return videoMediaProcessor.extractAudio(mediaBytes, ext);
        } catch (VideoMediaProcessor.MediaProcessingException ex) {
            log.warn("Audio extraction failed for msg_id={}: {}", msgId, ex.getMessage());
            return Optional.empty();
        }
    }

    private void transcribeAndPersist(
            long chatId,
            MessageRecord msg,
            String mimeType,
            byte[] audioBytes,
            String audioFormat,
            ResolvedPolicy policy,
            Map<Long, MediaArtifact> turnArtifacts,
            List<String> mediaGateNotices)
            throws InterruptedException {
        try {
            SpeechToTextClient.TranscriptionResult stt = speechToTextClient.transcribe(
                    chatId,
                    msg.msgId(),
                    audioBytes,
                    audioFormat,
                    policy.sttModel(),
                    policy.sttExtractTone());
            if (isNonBlank(stt.transcript())) {
                MediaArtifact artifact = upsertArtifact(
                        chatId,
                        msg,
                        mimeType,
                        stt.transcript(),
                        stt.toneNote(),
                        null,
                        null,
                        stt.provider());
                turnArtifacts.put(msg.msgId(), artifact);
            }
        } catch (RuntimeException ex) {
            log.warn("STT failed for chat_id={} msg_id={}: {}", chatId, msg.msgId(), ex.getMessage());
            mediaGateNotices.add("[media_note: msg_id=" + msg.msgId() + " audio transcription unavailable]");
        }
    }

    private void triggerAsyncVisionSummary(
            TurnMediaInput input,
            MessageRecord msg,
            String mimeType,
            List<LlmContentPart.ImagePart> images) {
        if (imageSummaryService == null || images.isEmpty()) {
            return;
        }
        int contextLimit = Math.max(1, mediaProperties.getVisionSummary().getContextMessageCount());
        List<MessageRecord> history = input.allHistoryMessages();
        List<MessageRecord> tail = history.stream()
                .filter(Objects::nonNull)
                .filter(m -> m.msgId() <= msg.msgId())
                .sorted(Comparator.comparingLong(MessageRecord::msgId))
                .toList();
        int start = Math.max(0, tail.size() - contextLimit);
        List<String> contextLines = new ArrayList<>();
        for (int i = start; i < tail.size(); i++) {
            MessageRecord m = tail.get(i);
            if (m.msgId() == msg.msgId()) {
                continue;
            }
            if (isNonBlank(m.text())) {
                String speaker = "peer".equals(m.origin()) ? "peer" : "owner";
                contextLines.add("[#" + m.msgId() + "] " + speaker + ": " + m.text().strip());
            }
        }
        MediaMetadata meta = msg.mediaMeta();
        imageSummaryService.summarizeAsync(new ImageSummaryService.SummaryRequest(
                input.chatId(),
                msg.msgId(),
                msg.mediaType(),
                mimeType,
                meta != null ? meta.sizeBytes() : null,
                meta != null ? meta.durationSec() : null,
                msg.text(),
                input.policy(),
                images,
                contextLines));
    }

    private PreLlmEscalation handleDownloadFailure(
            TurnMediaInput input,
            MessageRecord msg,
            TgCadenceMediaClient.MediaDownloadException ex,
            boolean canPromptSoftStall,
            List<String> mediaGateNotices)
            throws InterruptedException {
        log.warn(
                "Media download failed for chat_id={} msg_id={} status={} reason={}: {}",
                input.chatId(),
                msg.msgId(),
                ex.statusCode(),
                ex.reason(),
                ex.getMessage());
        if (ex.oversized()) {
            String reasonSlug = ("video".equalsIgnoreCase(msg.mediaType()) || "video_note".equalsIgnoreCase(msg.mediaType()))
                    ? "large_video"
                    : "oversized_media";
            HermesWebhookEvent.MediaThumbnail thumb =
                    fetchThumbnailSafely(input.dialogMcpUrl(), input.dialogMcpToken(), msg.msgId());
            if (!canPromptSoftStall) {
                return new PreLlmEscalation(reasonSlug, "Downloaded media exceeded byte cap", thumb);
            }
            mediaGateNotices.add(formatSoftStallEscalateCue(msg, reasonSlug, "media exceeded byte cap"));
            return null;
        }
        mediaGateNotices.add("[media_note: msg_id=" + msg.msgId() + " attachment download unavailable]");
        return null;
    }

    private HermesWebhookEvent.MediaThumbnail fetchThumbnailSafely(
            String dialogMcpUrl, String dialogMcpToken, long msgId) throws InterruptedException {
        if (mediaClient == null) {
            return null;
        }
        try {
            TgCadenceMediaClient.DownloadedMedia thumb =
                    mediaClient.download(dialogMcpUrl, dialogMcpToken, msgId, true);
            if (thumb.bytes().length == 0) {
                return null;
            }
            String mime = thumb.mimeType().startsWith("image/") ? thumb.mimeType() : "image/jpeg";
            return new HermesWebhookEvent.MediaThumbnail(
                    mime, Base64.getEncoder().encodeToString(thumb.bytes()));
        } catch (RuntimeException ex) {
            log.debug("Thumbnail prefetch unavailable for msg_id={}: {}", msgId, ex.getMessage());
            return null;
        }
    }

    private Optional<MediaArtifact> findCachedArtifact(long chatId, long msgId) {
        if (mediaArtifactRepository == null) {
            return Optional.empty();
        }
        return mediaArtifactRepository.findByChatIdAndMsgId(chatId, msgId);
    }

    private MediaArtifact upsertArtifact(
            long chatId,
            MessageRecord msg,
            String mimeType,
            String transcript,
            String toneNote,
            String summaryText,
            String extractedText,
            String provider) {
        Instant now = clock.instant();
        MediaMetadata meta = msg.mediaMeta();
        MediaArtifact artifact = new MediaArtifact(
                chatId,
                msg.msgId(),
                msg.mediaType(),
                firstNonBlank(mimeType, meta != null ? meta.mimeType() : null),
                meta != null ? meta.sizeBytes() : null,
                meta != null ? meta.durationSec() : null,
                transcript,
                toneNote,
                summaryText,
                extractedText,
                provider,
                now,
                now);
        if (mediaArtifactRepository != null) {
            mediaArtifactRepository.upsert(artifact);
            return mediaArtifactRepository.findByChatIdAndMsgId(chatId, msg.msgId()).orElse(artifact);
        }
        return artifact;
    }

    private MediaEvaluation evaluateWithVisionGate(
            ResolvedPolicy policy, MessageRecord msg, boolean supportsVision) {
        MediaEvaluation eval = mediaPolicyEvaluator.evaluate(policy, toPolicyMetadata(msg));
        if (eval.action() == MediaAction.PROCESS
                && (eval.route() == MediaRoute.STATIC_IMAGE_VISION || eval.route() == MediaRoute.VIDEO_KEYFRAMES)
                && !supportsVision) {
            // ADR 0004 §2: non-vision persona models fail closed into vision_unsupported escalation.
            return new MediaEvaluation(
                    MediaAction.ESCALATE, MediaRoute.ESCALATION_THUMBNAIL, "vision_unsupported");
        }
        return eval;
    }

    private static com.impatient0.envoy.policy.MediaMetadata toPolicyMetadata(MessageRecord msg) {
        MediaMetadata meta = msg.mediaMeta();
        if (meta == null) {
            return new com.impatient0.envoy.policy.MediaMetadata(
                    msg.mediaType(), null, null, null, null, null);
        }
        return new com.impatient0.envoy.policy.MediaMetadata(
                msg.mediaType(),
                meta.durationSec(),
                meta.sizeBytes(),
                meta.mimeType(),
                meta.fileName(),
                meta.stickerEmoji());
    }

    private static boolean isDangerousOrDisallowed(String evalReason) {
        if (evalReason == null) {
            return false;
        }
        String lower = evalReason.toLowerCase(Locale.ROOT);
        return lower.contains("dangerous archive or executable")
                || lower.contains("not allowlisted")
                || lower.contains("missing extension and mime_type")
                || lower.contains("generic mime_type without extension")
                || lower.contains("negative media metadata");
    }

    static String mapBenignReason(String mediaType, String evalReason) {
        if ("vision_unsupported".equals(evalReason)) {
            return "vision_unsupported";
        }
        String type = mediaType == null ? "" : mediaType.trim().toLowerCase(Locale.ROOT);
        String lower = evalReason == null ? "" : evalReason.toLowerCase(Locale.ROOT);
        if (lower.contains("exceeds")) {
            if ("video".equals(type) || "video_note".equals(type)) {
                return "large_video";
            }
            return "oversized_media";
        }
        return "unsupported_media";
    }

    private static String buildEscalationSummary(MessageRecord msg, MediaEvaluation eval) {
        StringBuilder sb = new StringBuilder("Inbound ").append(msg.mediaType()).append(" attachment");
        if (msg.mediaMeta() != null && isNonBlank(msg.mediaMeta().fileName())) {
            sb.append(" (\"").append(msg.mediaMeta().fileName().strip()).append("\")");
        }
        sb.append(" gated at msg_id=").append(msg.msgId()).append(": ").append(eval.reason());
        return sb.toString();
    }

    private static String formatDeclineNotice(MessageRecord msg, String reason) {
        return "[media_gate: decline_naturally msg_id="
                + msg.msgId()
                + " media_type=\""
                + sanitizeAttr(msg.mediaType())
                + "\" reason=\""
                + sanitizeAttr(reason)
                + "\" instruction=\"Decline this attachment naturally in the owner's voice without claiming you opened or viewed it.\"]";
    }

    // ADR 0004 §4: cue mid-chat models explicitly so soft_stall_bubbles is populated rather than left empty.
    static String formatSoftStallEscalateCue(
            MessageRecord msg, String canonicalReason, String detail) {
        return "[media_gate: escalate reason="
                + canonicalReason
                + " msg_id="
                + msg.msgId()
                + " media_type=\""
                + sanitizeAttr(msg.mediaType())
                + "\" detail=\""
                + sanitizeAttr(detail)
                + "\" instruction=\"Envoy is active/recently in chat with the peer (Mode 2 Soft-Stall). Call escalate_to_owner with reason=\\\""
                + canonicalReason
                + "\\\", a concise summary, AND a non-empty soft_stall_bubbles array (1-2 brief natural bubbles in the owner's voice acknowledging you'll check it shortly — do NOT leave soft_stall_bubbles empty).\"]";
    }

    private static String sanitizeAttr(String raw) {
        return raw == null ? "" : raw.replace('\n', ' ').replace("\"", "\\\"").strip();
    }

    private static String inferAudioFormat(String mimeType, String fileName) {
        String baseMime = mimeType == null ? "" : mimeType.trim().toLowerCase(Locale.ROOT);
        int semi = baseMime.indexOf(';');
        if (semi >= 0) {
            baseMime = baseMime.substring(0, semi).trim();
        }
        return switch (baseMime) {
            case "audio/ogg", "audio/opus", "application/ogg" -> "ogg";
            case "audio/mpeg", "audio/mp3" -> "mp3";
            case "audio/wav", "audio/x-wav", "audio/wave" -> "wav";
            case "audio/mp4", "audio/m4a", "audio/x-m4a" -> "m4a";
            case "audio/flac" -> "flac";
            case "audio/webm" -> "webm";
            default -> {
                String ext = inferExtension(fileName, null, ".ogg");
                yield ext.startsWith(".") ? ext.substring(1) : ext;
            }
        };
    }

    private static String inferExtension(String fileName, String mimeType, String defaultExt) {
        if (fileName != null && !fileName.isBlank()) {
            String trimmed = fileName.strip().toLowerCase(Locale.ROOT);
            int dot = trimmed.lastIndexOf('.');
            if (dot >= 0 && dot < trimmed.length() - 1) {
                return trimmed.substring(dot);
            }
        }
        if (mimeType != null && !mimeType.isBlank()) {
            String lower = mimeType.strip().toLowerCase(Locale.ROOT);
            if (lower.startsWith("video/webm")) {
                return ".webm";
            }
            if (lower.startsWith("video/mp4")) {
                return ".mp4";
            }
            if (lower.startsWith("audio/ogg") || lower.startsWith("audio/opus")) {
                return ".ogg";
            }
            if (lower.startsWith("audio/mpeg")) {
                return ".mp3";
            }
        }
        return defaultExt;
    }

    private static String normalizeImageMime(String rawMime, String mediaType) {
        if (rawMime != null) {
            String lower = rawMime.trim().toLowerCase(Locale.ROOT);
            if (lower.startsWith("image/")) {
                return lower;
            }
        }
        return "sticker".equalsIgnoreCase(mediaType) ? "image/webp" : "image/jpeg";
    }

    private static String metaFileName(MessageRecord msg) {
        return msg.mediaMeta() != null ? msg.mediaMeta().fileName() : null;
    }

    private static String metaMimeType(MessageRecord msg) {
        return msg.mediaMeta() != null ? msg.mediaMeta().mimeType() : null;
    }

    private static String firstNonBlank(String a, String b) {
        if (isNonBlank(a)) {
            return a.strip();
        }
        return isNonBlank(b) ? b.strip() : null;
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    public record TurnMediaInput(
            long chatId,
            ResolvedPolicy policy,
            String dialogMcpUrl,
            String dialogMcpToken,
            List<MessageRecord> allHistoryMessages,
            List<MessageRecord> activePeerMessages,
            boolean supportsVision,
            boolean recentlyInChat,
            int unreadCount) {

        public TurnMediaInput {
            Objects.requireNonNull(policy, "policy must not be null");
            allHistoryMessages = allHistoryMessages == null ? List.of() : List.copyOf(allHistoryMessages);
            activePeerMessages = activePeerMessages == null ? List.of() : List.copyOf(activePeerMessages);
        }
    }

    public record PreLlmEscalation(
            String reason,
            String summary,
            HermesWebhookEvent.MediaThumbnail thumbnail) {}

    public record PendingSoftStallEscalation(
            String reason,
            String summary,
            HermesWebhookEvent.MediaThumbnail thumbnail) {}

    public record TurnMediaPlan(
            PreLlmEscalation preLlmSilentEscalation,
            PendingSoftStallEscalation pendingSoftStallEscalation,
            Map<Long, MediaArtifact> turnArtifacts,
            Map<Long, List<LlmContentPart.ImagePart>> activeImagePartsByMsgId,
            Set<Long> activeVisualMsgIds,
            List<String> mediaGateNotices) {

        public TurnMediaPlan {
            turnArtifacts = turnArtifacts == null ? Map.of() : Map.copyOf(turnArtifacts);
            activeImagePartsByMsgId =
                    activeImagePartsByMsgId == null ? Map.of() : Map.copyOf(activeImagePartsByMsgId);
            activeVisualMsgIds = activeVisualMsgIds == null ? Set.of() : Set.copyOf(activeVisualMsgIds);
            mediaGateNotices = mediaGateNotices == null ? List.of() : List.copyOf(mediaGateNotices);
        }

        public static TurnMediaPlan empty() {
            return new TurnMediaPlan(null, null, Map.of(), Map.of(), Set.of(), List.of());
        }

        public static TurnMediaPlan preLlm(PreLlmEscalation escalation) {
            return new TurnMediaPlan(escalation, null, Map.of(), Map.of(), Set.of(), List.of());
        }

        public boolean shouldShortCircuitPreLlm() {
            return preLlmSilentEscalation != null;
        }
    }

    private record EvaluatedAttachment(MessageRecord message, MediaEvaluation evaluation) {}
}
