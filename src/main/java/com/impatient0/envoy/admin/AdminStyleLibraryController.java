package com.impatient0.envoy.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.runner.StyleLibraryService;
import com.impatient0.envoy.runner.StyleLibraryService.DeleteResult;
import com.impatient0.envoy.runner.StyleLibraryService.SaveRequest;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryDetail;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryNotFoundException;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibrarySummary;
import com.impatient0.envoy.runner.StyleLibraryTransferService;
import com.impatient0.envoy.runner.StyleLibraryTransferService.ExportBundle;
import com.impatient0.envoy.runner.StyleLibraryTransferService.ImportResult;
import com.impatient0.envoy.runner.StyleProfileExtractorService;
import com.impatient0.envoy.runner.StyleProfileExtractorService.ExtractRequest;
import com.impatient0.envoy.runner.StyleProfileExtractorService.ExtractionPreview;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedStyleProfile;
import java.util.List;
import java.util.Objects;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Authenticated Admin REST endpoints for managing reusable {@code style_library_profiles},
 * multi-chat de-identifying style extraction previews, cloning, and portable
 * {@code .envoy-style.json} {@code v1} export/import (ADR 0017 §4–§5).
 */
@RestController
@RequestMapping("/admin/api/style-library")
public class AdminStyleLibraryController {

    private final StyleLibraryService styleLibraryService;
    private final StyleProfileExtractorService extractorService;
    private final StyleLibraryTransferService transferService;

    public AdminStyleLibraryController(
            StyleLibraryService styleLibraryService,
            StyleProfileExtractorService extractorService,
            StyleLibraryTransferService transferService) {
        this.styleLibraryService = Objects.requireNonNull(
                styleLibraryService, "styleLibraryService must not be null");
        this.extractorService = Objects.requireNonNull(
                extractorService, "extractorService must not be null");
        this.transferService = Objects.requireNonNull(
                transferService, "transferService must not be null");
    }

    @GetMapping
    public StyleLibraryListResponse listProfiles() {
        return new StyleLibraryListResponse(styleLibraryService.list());
    }

    @GetMapping("/{slug}")
    public StyleLibraryDetail getProfile(@PathVariable("slug") String slug) {
        String validSlug = StyleLibraryService.validateSlug(slug);
        return styleLibraryService.findBySlug(validSlug)
                .orElseThrow(() -> new StyleLibraryNotFoundException(
                        "Style library profile '" + validSlug + "' not found"));
    }

    @PostMapping
    public ResponseEntity<StyleLibraryDetail> createProfile(
            @RequestBody(required = false) CreateStyleLibraryRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        CuratedStyleProfile curated = request.curated() == null
                ? new CuratedStyleProfile(List.of(), List.of(), List.of(), List.of())
                : request.curated();
        SaveRequest saveRequest = new SaveRequest(
                request.name(),
                request.description(),
                curated,
                request.metrics(),
                request.pragmatics(),
                request.sourceMeta(),
                request.curatedModel());
        StyleLibraryDetail created = styleLibraryService.create(request.slug(), saveRequest);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PutMapping("/{slug}")
    public StyleLibraryDetail updateProfile(
            @PathVariable("slug") String slug,
            @RequestBody(required = false) SaveRequest request) {
        return styleLibraryService.update(slug, request);
    }

    @PostMapping("/{slug}/clone")
    public ResponseEntity<StyleLibraryDetail> cloneProfile(
            @PathVariable("slug") String slug,
            @RequestBody(required = false) CloneStyleLibraryRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        StyleLibraryDetail cloned = styleLibraryService.cloneProfile(
                slug, request.slug(), request.name());
        return ResponseEntity.status(HttpStatus.CREATED).body(cloned);
    }

    @DeleteMapping("/{slug}")
    public DeleteResult deleteProfile(
            @PathVariable("slug") String slug,
            @RequestParam(value = "force", defaultValue = "false") boolean force) {
        return styleLibraryService.delete(slug, force);
    }

    @PostMapping("/extract")
    public ExtractionPreview extractPreview(
            @RequestBody(required = false) ExtractRequest request) {
        return extractorService.extractPreview(request);
    }

    @GetMapping("/{slug}/export")
    public ResponseEntity<ExportBundle> exportProfile(
            @PathVariable("slug") String slug,
            @RequestParam(value = "include_stickers", defaultValue = "false") boolean includeStickers) {
        ExportBundle bundle = transferService.exportBundle(slug, includeStickers);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(bundle.styleProfile().slug() + ".envoy-style.json")
                .build());
        return ResponseEntity.ok().headers(headers).body(bundle);
    }

    @PostMapping("/import")
    public ImportResult importProfile(
            @RequestParam(value = "dry_run", defaultValue = "false") boolean dryRun,
            @RequestParam(value = "target_slug", required = false) String targetSlug,
            @RequestParam(value = "overwrite", required = false) Boolean overwrite,
            @RequestBody(required = false) byte[] rawBody) {
        return transferService.importBundle(rawBody, dryRun, targetSlug, overwrite);
    }

    public record StyleLibraryListResponse(
            @JsonProperty("profiles") List<StyleLibrarySummary> profiles) {

        public StyleLibraryListResponse {
            profiles = profiles == null ? List.of() : List.copyOf(profiles);
        }
    }

    public record CreateStyleLibraryRequest(
            @JsonProperty("slug") String slug,
            @JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("curated") CuratedStyleProfile curated,
            @JsonProperty("metrics") StyleMetrics metrics,
            @JsonProperty("pragmatics") CuratedPragmaticsProfile pragmatics,
            @JsonProperty("source_meta") JsonNode sourceMeta,
            @JsonProperty("curated_model") String curatedModel) {}

    public record CloneStyleLibraryRequest(
            @JsonProperty("slug") String slug,
            @JsonProperty("name") String name) {}
}
