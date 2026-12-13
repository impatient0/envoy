package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.runner.StyleLibraryService.SaveRequest;
import com.impatient0.envoy.runner.StyleLibraryService.ScopeReference;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryConflictException;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryDetail;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryNotFoundException;
import com.impatient0.envoy.runner.StyleLibraryService.ValidatedSavePayload;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.CuratedStyleProfile;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Portable {@code .envoy-style.json} ({@code schema_version: 1}) export and validated import service
 * with local {@code tg-cadence} sticker availability probing (ADR 0017 §5).
 */
public class StyleLibraryTransferService {

    public static final int SCHEMA_VERSION_V1 = 1;
    public static final int MAX_IMPORT_BYTES = 1024 * 1024;
    public static final int MAX_STICKER_PROBE_COUNT = 30;

    private final StyleLibraryService styleLibraryService;
    private final TgCadenceMediaClient mediaClient;
    private final TgCadenceMcpProperties cadenceProperties;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public StyleLibraryTransferService(
            StyleLibraryService styleLibraryService,
            TgCadenceMediaClient mediaClient,
            TgCadenceMcpProperties cadenceProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        this.styleLibraryService = Objects.requireNonNull(
                styleLibraryService, "styleLibraryService must not be null");
        this.mediaClient = Objects.requireNonNull(mediaClient, "mediaClient must not be null");
        this.cadenceProperties = Objects.requireNonNull(
                cadenceProperties, "cadenceProperties must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Exports a saved library profile into the portable {@code .envoy-style.json} {@code v1}
     * format, omitting {@code pragmatics.stickers} unless {@code includeStickers} is {@code true}.
     */
    public ExportBundle exportBundle(String rawSlug, boolean includeStickers) {
        String slug = StyleLibraryService.validateSlug(rawSlug);
        StyleLibraryDetail detail = styleLibraryService.findBySlug(slug)
                .orElseThrow(() -> new StyleLibraryNotFoundException(
                        "Style library profile '" + slug + "' not found"));

        ExportPragmatics exportPragmatics = null;
        if (detail.pragmatics() != null) {
            List<CuratedStickerEntry> stickers = includeStickers
                    ? detail.pragmatics().stickers()
                    : null;
            exportPragmatics = new ExportPragmatics(
                    stickers,
                    detail.pragmatics().emojis(),
                    detail.pragmatics().reactions());
        }

        ExportedStyleProfile exportedProfile = new ExportedStyleProfile(
                detail.slug(),
                detail.name(),
                detail.description(),
                detail.metrics(),
                detail.curated(),
                exportPragmatics);
        return new ExportBundle(SCHEMA_VERSION_V1, clock.instant(), exportedProfile);
    }

    /**
     * Validates and optionally commits an uploaded {@code .envoy-style.json} {@code v1} bundle,
     * probing any imported stickers against local {@code tg-cadence} (capped at 30 probes) and
     * auto-disabling missing or unreachable stickers with explicit warnings.
     */
    public ImportResult importBundle(
            byte[] rawBody,
            boolean dryRun,
            String targetSlugOverride,
            Boolean overwriteOverride) {
        if (rawBody == null || rawBody.length == 0) {
            throw new IllegalArgumentException("Import payload must not be empty");
        }
        if (rawBody.length > MAX_IMPORT_BYTES) {
            throw new IllegalArgumentException(
                    "Import payload exceeds maximum allowed size of " + MAX_IMPORT_BYTES + " bytes");
        }

        JsonNode root;
        try {
            root = jsonMapper.readTree(rawBody);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Malformed JSON import payload: " + ex.getOriginalMessage(), ex);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Import payload must be a JSON object");
        }

        JsonNode bundleNode = root;
        String wrapperTargetSlug = null;
        boolean wrapperOverwrite = false;
        if (root.has("bundle")) {
            bundleNode = root.get("bundle");
            if (bundleNode == null || !bundleNode.isObject()) {
                throw new IllegalArgumentException("bundle must be a JSON object");
            }
            JsonNode slugNode = root.get("target_slug");
            if (slugNode != null && !slugNode.isNull()) {
                if (!slugNode.isString()) {
                    throw new IllegalArgumentException("target_slug must be a string");
                }
                wrapperTargetSlug = slugNode.asString();
            }
            JsonNode overwriteNode = root.get("overwrite");
            if (overwriteNode != null && !overwriteNode.isNull()) {
                if (!overwriteNode.isBoolean()) {
                    throw new IllegalArgumentException("overwrite must be a boolean");
                }
                wrapperOverwrite = overwriteNode.asBoolean();
            }
        }

        String effectiveTargetSlug = (targetSlugOverride != null && !targetSlugOverride.isBlank())
                ? targetSlugOverride
                : wrapperTargetSlug;
        boolean effectiveOverwrite = overwriteOverride != null ? overwriteOverride : wrapperOverwrite;

        JsonNode versionNode = bundleNode.get("schema_version");
        if (versionNode == null || !versionNode.isIntegralNumber() || versionNode.asInt() != SCHEMA_VERSION_V1) {
            throw new IllegalArgumentException(
                    "Unsupported or missing schema_version; expected integer " + SCHEMA_VERSION_V1);
        }

        JsonNode profileNode = bundleNode.get("style_profile");
        if (profileNode == null || !profileNode.isObject()) {
            throw new IllegalArgumentException("style_profile must be a JSON object");
        }

        ImportedStyleProfile imported;
        try {
            imported = jsonMapper.treeToValue(profileNode, ImportedStyleProfile.class);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException(
                    "Invalid style_profile structure: " + ex.getOriginalMessage(), ex);
        }
        if (imported == null) {
            throw new IllegalArgumentException("style_profile must not be null");
        }

        String originalSlug = StyleLibraryService.validateSlug(imported.slug());
        String resolvedSlug = (effectiveTargetSlug != null && !effectiveTargetSlug.isBlank())
                ? StyleLibraryService.validateSlug(effectiveTargetSlug)
                : originalSlug;

        ValidatedSavePayload normalized = styleLibraryService.validateAndNormalizeSaveRequest(new SaveRequest(
                imported.name(),
                imported.description(),
                imported.curated(),
                imported.metrics(),
                imported.pragmatics(),
                null,
                null));

        List<String> warnings = new ArrayList<>();
        CuratedPragmaticsProfile finalPragmatics = normalized.pragmatics();
        if (finalPragmatics != null && !finalPragmatics.stickers().isEmpty()) {
            finalPragmatics = probeAndNormalizeImportedStickers(finalPragmatics, warnings);
        }

        boolean collision = styleLibraryService.existsBySlug(resolvedSlug);
        SaveRequest saveRequest = new SaveRequest(
                normalized.name(),
                normalized.description(),
                normalized.curated(),
                normalized.metrics(),
                finalPragmatics,
                null,
                null);

        if (dryRun) {
            Instant now = clock.instant();
            List<ScopeReference> refs = collision
                    ? styleLibraryService.findReferencingScopes(resolvedSlug)
                    : List.of();
            StyleLibraryDetail preview = new StyleLibraryDetail(
                    resolvedSlug,
                    normalized.name(),
                    normalized.description(),
                    normalized.curated(),
                    normalized.metrics(),
                    finalPragmatics,
                    null,
                    null,
                    refs,
                    now,
                    now);
            return new ImportResult(
                    true,
                    false,
                    SCHEMA_VERSION_V1,
                    originalSlug,
                    resolvedSlug,
                    collision,
                    effectiveOverwrite,
                    List.copyOf(warnings),
                    preview);
        }

        if (collision && !effectiveOverwrite) {
            throw new StyleLibraryConflictException(
                    "Style library profile '" + resolvedSlug
                            + "' already exists; pass overwrite=true or target_slug",
                    List.of());
        }

        StyleLibraryDetail saved = styleLibraryService.saveImported(
                resolvedSlug, saveRequest, effectiveOverwrite);
        return new ImportResult(
                false,
                true,
                SCHEMA_VERSION_V1,
                originalSlug,
                resolvedSlug,
                collision,
                effectiveOverwrite,
                List.copyOf(warnings),
                saved);
    }

    private CuratedPragmaticsProfile probeAndNormalizeImportedStickers(
            CuratedPragmaticsProfile pragmatics, List<String> warnings) {
        for (CuratedStickerEntry entry : pragmatics.stickers()) {
            TgCadenceMediaClient.validateStickerId(entry.stickerId());
        }

        String token = resolveProbeToken(cadenceProperties);
        if (token == null) {
            List<CuratedStickerEntry> disabledAll = pragmatics.stickers().stream()
                    .map(s -> s.withDisabled(true))
                    .toList();
            warnings.add("Local tg-cadence ro_token is unavailable; imported "
                    + disabledAll.size() + " sticker(s) with disabled=true.");
            return new CuratedPragmaticsProfile(disabledAll, pragmatics.emojis(), pragmatics.reactions());
        }

        Map<String, Boolean> availableById = new HashMap<>();
        int probedCount = 0;
        boolean probeCapWarned = false;
        List<CuratedStickerEntry> adjusted = new ArrayList<>(pragmatics.stickers().size());

        for (CuratedStickerEntry entry : pragmatics.stickers()) {
            String stickerId = entry.stickerId();
            Boolean knownAvailable = availableById.get(stickerId);
            if (knownAvailable == null) {
                if (probedCount >= MAX_STICKER_PROBE_COUNT) {
                    knownAvailable = false;
                    availableById.put(stickerId, false);
                    if (!probeCapWarned) {
                        warnings.add("Sticker probe cap (" + MAX_STICKER_PROBE_COUNT
                                + ") reached; remaining stickers were imported with disabled=true.");
                        probeCapWarned = true;
                    }
                } else {
                    probedCount++;
                    knownAvailable = probeSingleSticker(token, stickerId, warnings);
                    availableById.put(stickerId, knownAvailable);
                }
            }
            adjusted.add(knownAvailable ? entry : entry.withDisabled(true));
        }

        return new CuratedPragmaticsProfile(adjusted, pragmatics.emojis(), pragmatics.reactions());
    }

    private boolean probeSingleSticker(String token, String stickerId, List<String> warnings) {
        try {
            mediaClient.downloadSticker(token, stickerId, true);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            warnings.add("Interrupted while probing sticker '" + stickerId + "'; imported with disabled=true.");
            return false;
        } catch (TgCadenceMediaClient.MediaDownloadException ex) {
            if (ex.statusCode() == 404
                    || "sticker_not_found".equals(ex.reason())
                    || "media_unavailable".equals(ex.reason())) {
                warnings.add("Sticker '" + stickerId + "' was not found on local tg-cadence (HTTP "
                        + ex.statusCode() + "); imported with disabled=true.");
            } else {
                warnings.add("Sticker '" + stickerId + "' could not be verified on local tg-cadence ("
                        + ex.reason() + "); imported with disabled=true.");
            }
            return false;
        }
    }

    private static String resolveProbeToken(TgCadenceMcpProperties properties) {
        if (properties.hasRoToken()) {
            return properties.roToken().strip();
        }
        if (properties.hasControlToken()) {
            return properties.controlToken().strip();
        }
        return null;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExportBundle(
            @JsonProperty("schema_version") int schemaVersion,
            @JsonProperty("exported_at") Instant exportedAt,
            @JsonProperty("style_profile") ExportedStyleProfile styleProfile) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExportedStyleProfile(
            @JsonProperty("slug") String slug,
            @JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("metrics") StyleMetrics metrics,
            @JsonProperty("curated") CuratedStyleProfile curated,
            @JsonProperty("pragmatics") ExportPragmatics pragmatics) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExportPragmatics(
            @JsonProperty("stickers") List<CuratedStickerEntry> stickers,
            @JsonProperty("emojis") List<CuratedEmojiEntry> emojis,
            @JsonProperty("reactions") List<CuratedReactionEntry> reactions) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ImportedStyleProfile(
            @JsonProperty("slug") String slug,
            @JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("metrics") StyleMetrics metrics,
            @JsonProperty("curated") CuratedStyleProfile curated,
            @JsonProperty("pragmatics") CuratedPragmaticsProfile pragmatics) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ImportResult(
            @JsonProperty("dry_run") boolean dryRun,
            @JsonProperty("persisted") boolean persisted,
            @JsonProperty("schema_version") int schemaVersion,
            @JsonProperty("original_slug") String originalSlug,
            @JsonProperty("resolved_slug") String resolvedSlug,
            @JsonProperty("collision") boolean collision,
            @JsonProperty("overwrite") boolean overwrite,
            @JsonProperty("warnings") List<String> warnings,
            @JsonProperty("profile") StyleLibraryDetail profile) {

        public ImportResult {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }
}
