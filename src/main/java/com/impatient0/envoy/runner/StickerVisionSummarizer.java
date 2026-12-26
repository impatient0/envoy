package com.impatient0.envoy.runner;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.PromptBlock;
import com.impatient0.envoy.llm.ResolvedLlmRoute;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ContextWindow;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.StickerContextEntry;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.media.ImageSummaryService;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StickerVisualEntry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared global {@code sticker_visual_cache} lookup and hybrid 3-format sticker vision
 * summarization helper used by per-chat pragmatics curation, multi-chat style extraction, and
 * reusable style-library resolution (ADR 0013 §2, ADR 0017 §4).
 */
final class StickerVisionSummarizer {

    private static final Logger log = LoggerFactory.getLogger(StickerVisionSummarizer.class);
    private static final String VISION_SYSTEM_RESOURCE = "prompts/sticker-vision-summary.md";
    private static final int MAX_WEBM_KEYFRAMES = 3;
    private static final int VISION_MAX_OUTPUT_TOKENS = 256;

    private final StickerVisualCacheRepository visualCacheRepository;
    private final DialogTurnRunner.DialogTokenMinter tokenMinter;
    private final TgCadenceMediaClient mediaClient;
    private final VideoMediaProcessor videoMediaProcessor;
    private final LlmRouter llmRouter;
    private final Clock clock;
    private final int maxVisionSummariesPerRun;
    private final Duration visionSummaryTimeout;
    private final int tokenTtlSec;
    private final String visionSystemPrompt;

    StickerVisionSummarizer(
            StickerVisualCacheRepository visualCacheRepository,
            DialogTurnRunner.DialogTokenMinter tokenMinter,
            TgCadenceMediaClient mediaClient,
            VideoMediaProcessor videoMediaProcessor,
            LlmRouter llmRouter,
            Clock clock,
            int maxVisionSummariesPerRun,
            Duration visionSummaryTimeout,
            int tokenTtlSec,
            String visionSystemPrompt) {
        this.visualCacheRepository = Objects.requireNonNull(
                visualCacheRepository, "visualCacheRepository must not be null");
        this.tokenMinter = Objects.requireNonNull(tokenMinter, "tokenMinter must not be null");
        this.mediaClient = Objects.requireNonNull(mediaClient, "mediaClient must not be null");
        this.videoMediaProcessor =
                Objects.requireNonNull(videoMediaProcessor, "videoMediaProcessor must not be null");
        this.llmRouter = Objects.requireNonNull(llmRouter, "llmRouter must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");

        if (maxVisionSummariesPerRun < 0) {
            throw new IllegalArgumentException(
                    "envoy.style-curator.max-vision-summaries-per-run must not be negative");
        }
        Duration resolvedVisionTimeout =
                Objects.requireNonNull(visionSummaryTimeout, "visionSummaryTimeout must not be null");
        if (resolvedVisionTimeout.isNegative() || resolvedVisionTimeout.isZero()) {
            throw new IllegalArgumentException("visionSummaryTimeout must be positive");
        }

        this.maxVisionSummariesPerRun = maxVisionSummariesPerRun;
        this.visionSummaryTimeout = resolvedVisionTimeout;
        this.tokenTtlSec = tokenTtlSec > 0
                ? tokenTtlSec
                : StickerEmojiPragmaticsService.DEFAULT_TOKEN_TTL_SEC;
        this.visionSystemPrompt = Objects.requireNonNull(
                visionSystemPrompt, "visionSystemPrompt must not be null").trim();
    }

    static String defaultVisionSystemPrompt() {
        return PromptResourceLoader.loadClasspathResource(VISION_SYSTEM_RESOURCE);
    }

    /**
     * Non-blocking batch lookup of cached global visual descriptions keyed by {@code sticker_id}
     * (ADR 0013 §2–§3).
     */
    static Map<String, String> findVisualSummaries(
            StickerVisualCacheRepository visualCacheRepository,
            Collection<String> stickerIds) {
        if (stickerIds == null || stickerIds.isEmpty()) {
            return Map.of();
        }
        List<StickerVisualEntry> entries = visualCacheRepository.findByStickerIds(stickerIds);
        if (entries.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>(entries.size());
        for (StickerVisualEntry entry : entries) {
            if (entry != null
                    && entry.stickerId() != null
                    && entry.visualSummary() != null
                    && !entry.visualSummary().isBlank()) {
                out.put(entry.stickerId(), entry.visualSummary().strip());
            }
        }
        return out;
    }

    Map<String, String> findVisualSummaries(Collection<String> stickerIds) {
        return findVisualSummaries(visualCacheRepository, stickerIds);
    }

    VisionPopulationResult populateForChat(
            long chatId, ResolvedPolicy policy, List<StickerContextEntry> stickers) {
        if (stickers == null || stickers.isEmpty()) {
            return new VisionPopulationResult(Map.of(), 0);
        }
        List<StickerVisionCandidate> candidates = new ArrayList<>(stickers.size());
        for (StickerContextEntry entry : stickers) {
            candidates.add(new StickerVisionCandidate(chatId, entry));
        }
        Function<Long, String> modelLookup =
                policy == null ? null : ignored -> ImageSummaryService.resolveSummaryModel(policy);
        return populateMissing(candidates, modelLookup);
    }

    /**
     * Populates missing {@code sticker_visual_cache} rows across single- or multi-chat sticker
     * candidates grouped by source {@code chat_id} (ADR 0013 §2, ADR 0017 §4).
     */
    VisionPopulationResult populateMissing(
            List<StickerVisionCandidate> candidates,
            Function<Long, String> visionModelByChatId) {
        if (candidates == null || candidates.isEmpty()) {
            return new VisionPopulationResult(Map.of(), 0);
        }
        List<String> allIds = candidates.stream()
                .map(c -> c == null || c.entry() == null ? null : c.entry().stickerId())
                .filter(id -> id != null && !id.isBlank())
                .map(String::strip)
                .distinct()
                .toList();
        Map<String, String> summariesById = new LinkedHashMap<>(findVisualSummaries(allIds));

        if (maxVisionSummariesPerRun == 0 || visionModelByChatId == null) {
            return new VisionPopulationResult(summariesById, 0);
        }

        List<StickerVisionCandidate> missing = new ArrayList<>();
        Set<String> queuedIds = new HashSet<>();
        for (StickerVisionCandidate candidate : candidates) {
            if (candidate == null || candidate.entry() == null || candidate.sourceChatId() <= 0) {
                continue;
            }
            StickerContextEntry entry = candidate.entry();
            if (entry.stickerId() == null || entry.stickerId().isBlank()) {
                continue;
            }
            String stickerId = entry.stickerId().strip();
            if (summariesById.containsKey(stickerId) || !queuedIds.add(stickerId)) {
                continue;
            }
            if (entry.sampleMsgId() == null || entry.sampleMsgId() <= 0) {
                continue;
            }
            missing.add(candidate);
            if (missing.size() >= maxVisionSummariesPerRun) {
                break;
            }
        }
        if (missing.isEmpty()) {
            return new VisionPopulationResult(summariesById, 0);
        }

        Map<Long, List<StickerContextEntry>> byChat = new LinkedHashMap<>();
        for (StickerVisionCandidate candidate : missing) {
            byChat.computeIfAbsent(candidate.sourceChatId(), ignored -> new ArrayList<>())
                    .add(candidate.entry());
        }

        int addedCount = 0;
        for (Map.Entry<Long, List<StickerContextEntry>> chatGroup : byChat.entrySet()) {
            long sourceChatId = chatGroup.getKey();
            String visionModel = visionModelByChatId.apply(sourceChatId);
            if (visionModel == null || visionModel.isBlank() || "none".equalsIgnoreCase(visionModel)) {
                continue;
            }
            try {
                ResolvedLlmRoute route = llmRouter.resolveRoute(visionModel);
                if (route != null && !route.supportsVision()) {
                    log.debug(
                            "Skipping sticker vision summarization for chat_id={}: vision_summary_model '{}' has supportsVision=false",
                            sourceChatId,
                            visionModel);
                    continue;
                }
            } catch (RuntimeException ex) {
                log.warn(
                        "Skipping sticker vision summarization for chat_id={}: could not resolve model '{}': {}",
                        sourceChatId,
                        visionModel,
                        ex.getMessage());
                continue;
            }

            MintedDialogTokenResponse token;
            try {
                token = tokenMinter.mintDialogToken(sourceChatId, "ro", tokenTtlSec);
            } catch (RuntimeException ex) {
                log.warn(
                        "Failed to mint 'ro' dialog token for sticker vision summary on chat_id={}: {}",
                        sourceChatId,
                        ex.getMessage());
                continue;
            }
            if (token == null || token.dialogMcpToken() == null || token.dialogMcpToken().isBlank()) {
                continue;
            }

            for (StickerContextEntry entry : chatGroup.getValue()) {
                String stickerId = entry.stickerId().strip();
                try {
                    List<LlmContentPart.ImagePart> imageParts = downloadAndExtractStickerFrames(token, entry);
                    if (imageParts.isEmpty()) {
                        continue;
                    }
                    Optional<String> summaryOpt = summarizeStickerImages(sourceChatId, visionModel, entry, imageParts);
                    if (summaryOpt.isEmpty()) {
                        continue;
                    }
                    String summary = summaryOpt.get();
                    Instant now = clock.instant();
                    visualCacheRepository.upsert(new StickerVisualEntry(
                            stickerId,
                            entry.stickerSetName(),
                            entry.stickerEmoji(),
                            entry.animated(),
                            summary,
                            visionModel,
                            now,
                            now));
                    summariesById.put(stickerId, summary);
                    addedCount++;
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    log.debug("Sticker vision summarization interrupted for chat_id={}", sourceChatId);
                    return new VisionPopulationResult(summariesById, addedCount);
                } catch (RuntimeException ex) {
                    log.debug(
                            "Gracefully skipping sticker vision summary for chat_id={} sticker_id={}: {}",
                            sourceChatId,
                            stickerId,
                            ex.getMessage());
                }
            }
        }
        return new VisionPopulationResult(summariesById, addedCount);
    }

    /**
     * Hybrid 3-format sticker visual extraction (ADR 0013 §2):
     * <ul>
     *   <li>Static {@code .webp}: full download ({@code thumbOnly=false}).</li>
     *   <li>Video {@code .webm}: full download ({@code thumbOnly=false}) &rarr; 2–3 JPEG keyframes via
     *       {@link VideoMediaProcessor#extractKeyframes}, falling back to {@code thumbOnly=true} on failure.</li>
     *   <li>Animated {@code .tgs} (or unsupported full-download format): {@code thumbOnly=true} JPEG thumbnail,
     *       degrading gracefully to empty when unavailable ({@code 404}/{@code 415}/error).</li>
     * </ul>
     */
    private List<LlmContentPart.ImagePart> downloadAndExtractStickerFrames(
            MintedDialogTokenResponse token, StickerContextEntry entry) throws InterruptedException {
        long msgId = entry.sampleMsgId();
        try {
            TgCadenceMediaClient.DownloadedMedia downloaded =
                    mediaClient.download(token.dialogMcpUrl(), token.dialogMcpToken(), msgId, false);
            List<LlmContentPart.ImagePart> parts = extractImagePartsFromDownload(
                    token, msgId, downloaded, entry.animated());
            if (!parts.isEmpty() || !entry.animated()) {
                return parts;
            }
        } catch (TgCadenceMediaClient.MediaDownloadException ex) {
            if (!entry.animated()) {
                log.debug("Static sticker download failed for msg_id={} status={} reason={}",
                        msgId, ex.statusCode(), ex.reason());
                return List.of();
            }
            log.debug("Full animated sticker download unavailable for msg_id={} status={} ({}), trying thumb_only=true",
                    msgId, ex.statusCode(), ex.reason());
        }
        return downloadThumbnailFallback(token, msgId);
    }

    private List<LlmContentPart.ImagePart> extractImagePartsFromDownload(
            MintedDialogTokenResponse token,
            long msgId,
            TgCadenceMediaClient.DownloadedMedia downloaded,
            boolean animated) throws InterruptedException {
        if (downloaded == null || downloaded.bytes().length == 0) {
            return List.of();
        }
        if (isVideoWebm(downloaded)) {
            List<LlmContentPart.ImagePart> keyframes = extractWebmKeyframes(downloaded.bytes());
            return keyframes.isEmpty() ? downloadThumbnailFallback(token, msgId) : keyframes;
        }
        if (isTgsSticker(downloaded)) {
            return downloadThumbnailFallback(token, msgId);
        }
        if (animated && !isSupportedRasterImageMime(downloaded.mimeType())) {
            return List.of();
        }
        String imageMime = normalizeStickerImageMime(downloaded.mimeType(), "image/webp");
        return List.of(new LlmContentPart.ImagePart(
                imageMime, Base64.getEncoder().encodeToString(downloaded.bytes())));
    }

    private List<LlmContentPart.ImagePart> extractWebmKeyframes(byte[] bytes) throws InterruptedException {
        if (bytes.length == 0) {
            return List.of();
        }
        try {
            List<byte[]> frames = videoMediaProcessor.extractKeyframes(bytes, ".webm", null);
            if (frames == null || frames.isEmpty()) {
                return List.of();
            }
            int limit = Math.min(MAX_WEBM_KEYFRAMES, frames.size());
            List<LlmContentPart.ImagePart> parts = new ArrayList<>(limit);
            for (int i = 0; i < limit; i++) {
                byte[] frameBytes = frames.get(i);
                if (frameBytes != null && frameBytes.length > 0) {
                    parts.add(new LlmContentPart.ImagePart(
                            "image/jpeg", Base64.getEncoder().encodeToString(frameBytes)));
                }
            }
            return parts;
        } catch (VideoMediaProcessor.MediaProcessingException ex) {
            log.debug("Failed to extract .webm sticker keyframes ({}), falling back to thumbnail", ex.getMessage());
            return List.of();
        }
    }

    private List<LlmContentPart.ImagePart> downloadThumbnailFallback(
            MintedDialogTokenResponse token, long msgId) throws InterruptedException {
        try {
            TgCadenceMediaClient.DownloadedMedia thumb =
                    mediaClient.download(token.dialogMcpUrl(), token.dialogMcpToken(), msgId, true);
            if (thumb.bytes().length == 0) {
                return List.of();
            }
            if (isTgsSticker(thumb) || isVideoWebm(thumb)) {
                return List.of();
            }
            String imageMime = normalizeStickerImageMime(thumb.mimeType(), "image/jpeg");
            return List.of(new LlmContentPart.ImagePart(
                    imageMime, Base64.getEncoder().encodeToString(thumb.bytes())));
        } catch (TgCadenceMediaClient.MediaDownloadException ex) {
            log.debug("Sticker thumbnail unavailable for msg_id={} status={} reason={}",
                    msgId, ex.statusCode(), ex.reason());
            return List.of();
        }
    }

    private Optional<String> summarizeStickerImages(
            long chatId,
            String visionModel,
            StickerContextEntry entry,
            List<LlmContentPart.ImagePart> imageParts) throws InterruptedException {
        String promptText = buildStickerVisionUserPrompt(entry);
        List<LlmContentPart> parts = new ArrayList<>(1 + imageParts.size());
        parts.add(new LlmContentPart.TextPart(promptText));
        parts.addAll(imageParts);

        LlmRequest request = new LlmRequest(
                chatId,
                "sticker-vision-" + entry.stickerId(),
                visionModel,
                null,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock(visionSystemPrompt, false)),
                List.of(new LlmMessage(LlmMessage.Role.USER, parts, false, null, List.of())),
                VISION_MAX_OUTPUT_TOKENS,
                visionSummaryTimeout);

        try {
            String text = StyleProfileCuratorService.invokeLlmWithTimeout(
                    llmRouter, "envoy-sticker-vision-" + chatId, request, visionSummaryTimeout.toMillis());
            if (text == null || text.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(text.strip());
        } catch (InterruptedException ex) {
            throw ex;
        } catch (Exception ex) {
            log.debug("Sticker vision summary failed for sticker_id={} model={}: {}",
                    entry.stickerId(), visionModel, ex.getMessage());
            return Optional.empty();
        }
    }

    private static String buildStickerVisionUserPrompt(StickerContextEntry entry) {
        StringBuilder sb = new StringBuilder();
        sb.append("<sticker");
        if (entry.stickerEmoji() != null && !entry.stickerEmoji().isBlank()) {
            sb.append(" emoji=\"").append(entry.stickerEmoji().strip()).append('"');
        }
        if (entry.stickerSetName() != null && !entry.stickerSetName().isBlank()) {
            sb.append(" set=\"").append(entry.stickerSetName().strip()).append('"');
        }
        sb.append(" animated=\"").append(entry.animated()).append("\">\n");
        if (!entry.samples().isEmpty()) {
            ContextWindow firstSample = entry.samples().getFirst();
            if (firstSample != null && !firstSample.messages().isEmpty()) {
                sb.append("Recent thread context:\n");
                for (StyleCandidateMessage msg : firstSample.messages()) {
                    if (msg != null && msg.text() != null && !msg.text().isBlank()) {
                        sb.append("- ").append(msg.role()).append(": ").append(msg.text().strip()).append('\n');
                    }
                }
            }
        }
        sb.append("</sticker>\nDescribe this sticker visually in one concise sentence.");
        return sb.toString();
    }

    private static boolean isVideoWebm(TgCadenceMediaClient.DownloadedMedia media) {
        if (media == null) {
            return false;
        }
        String mime = media.mimeType() == null ? "" : media.mimeType().toLowerCase(Locale.ROOT);
        if (mime.startsWith("video/webm") || mime.equals("video/mp4")) {
            return true;
        }
        String fileName = media.fileName() == null ? "" : media.fileName().toLowerCase(Locale.ROOT);
        return fileName.endsWith(".webm");
    }

    private static boolean isTgsSticker(TgCadenceMediaClient.DownloadedMedia media) {
        if (media == null) {
            return false;
        }
        String mime = media.mimeType() == null ? "" : media.mimeType().toLowerCase(Locale.ROOT);
        if (mime.contains("tgsticker") || mime.equals("application/gzip") || mime.equals("application/x-gzip")) {
            return true;
        }
        String fileName = media.fileName() == null ? "" : media.fileName().toLowerCase(Locale.ROOT);
        return fileName.endsWith(".tgs");
    }

    private static boolean isSupportedRasterImageMime(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            return false;
        }
        String lower = mimeType.toLowerCase(Locale.ROOT);
        return lower.equals("image/webp")
                || lower.equals("image/jpeg")
                || lower.equals("image/jpg")
                || lower.equals("image/png")
                || lower.equals("image/gif");
    }

    private static String normalizeStickerImageMime(String rawMime, String defaultMime) {
        if (rawMime == null || rawMime.isBlank() || "application/octet-stream".equalsIgnoreCase(rawMime)) {
            return defaultMime;
        }
        String lower = rawMime.strip().toLowerCase(Locale.ROOT);
        return isSupportedRasterImageMime(lower) ? lower : defaultMime;
    }

    record StickerVisionCandidate(long sourceChatId, StickerContextEntry entry) {}

    record VisionPopulationResult(Map<String, String> summariesByStickerId, int addedCount) {}
}
