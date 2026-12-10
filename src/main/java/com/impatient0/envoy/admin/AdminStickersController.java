package com.impatient0.envoy.admin;

import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Authenticated fail-closed pass-through proxy for opaque {@code sticker_id} preview thumbnails
 * ({@code GET /admin/api/stickers/{stickerId}/thumbnail}), delegating to {@code tg-cadence}
 * {@code GET /media/sticker/{sticker_id}?thumb_only=true} with zero JVM heap byte caching
 * (ADR 0013 §3.4).
 */
@RestController
@RequestMapping("/admin/api/stickers")
public class AdminStickersController {

    private static final String CACHE_CONTROL_PRIVATE_DAY = "private, max-age=86400";
    private static final Set<String> ALLOWED_STATIC_RASTER_MIMES = Set.of(
            "image/webp",
            "image/jpeg",
            "image/png",
            "image/gif");

    private final TgCadenceMediaClient mediaClient;
    private final TgCadenceMcpProperties cadenceProperties;

    @Autowired
    public AdminStickersController(
            ObjectProvider<TgCadenceMediaClient> mediaClientProvider,
            ObjectProvider<TgCadenceMcpProperties> cadencePropertiesProvider) {
        this(
                mediaClientProvider == null ? null : mediaClientProvider.getIfAvailable(),
                cadencePropertiesProvider == null ? null : cadencePropertiesProvider.getIfAvailable());
    }

    public AdminStickersController(
            TgCadenceMediaClient mediaClient,
            TgCadenceMcpProperties cadenceProperties) {
        this.mediaClient = mediaClient;
        this.cadenceProperties = cadenceProperties;
    }

    @GetMapping("/{stickerId}/thumbnail")
    public ResponseEntity<?> getStickerThumbnail(
            @PathVariable("stickerId") String stickerId,
            HttpServletResponse response) {
        String validStickerId = TgCadenceMediaClient.validateStickerId(stickerId);

        if (mediaClient == null) {
            throw new IllegalStateException("tg-cadence media client is not configured");
        }
        String token = resolveToken(cadenceProperties);
        if (token == null) {
            throw new IllegalStateException("tg-cadence ro_token or control_token is not configured");
        }

        TgCadenceMediaClient.DownloadedMedia downloaded;
        try {
            downloaded = mediaClient.downloadSticker(token, validStickerId, true);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return jsonError(HttpStatus.SERVICE_UNAVAILABLE, "Interrupted while fetching sticker thumbnail");
        } catch (TgCadenceMediaClient.MediaDownloadException ex) {
            return mapDownloadException(ex);
        }

        String mime = downloaded.mimeType();
        if (!ALLOWED_STATIC_RASTER_MIMES.contains(mime)) {
            return jsonError(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "Unsupported sticker thumbnail MIME type: " + mime);
        }
        if (downloaded.bytes().length == 0) {
            throw new AdminNotFoundException("media_unavailable", "Upstream returned empty sticker thumbnail");
        }

        // ADR 0013 §3.4: Override EnvoyAdminAuthFilter's default no-store on valid static thumbnails
        // while keeping X-Content-Type-Options: nosniff intact and caching zero bytes in JVM heap.
        response.setHeader(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_PRIVATE_DAY);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(mime))
                .contentLength(downloaded.bytes().length)
                .body(downloaded.bytes());
    }

    private static String resolveToken(TgCadenceMcpProperties properties) {
        if (properties == null) {
            return null;
        }
        if (properties.hasRoToken()) {
            return properties.roToken().strip();
        }
        if (properties.hasControlToken()) {
            return properties.controlToken().strip();
        }
        return null;
    }

    private static ResponseEntity<Map<String, String>> mapDownloadException(
            TgCadenceMediaClient.MediaDownloadException ex) {
        int upstreamStatus = ex.statusCode();
        String reason = ex.reason();
        if (upstreamStatus == 404
                || "sticker_not_found".equals(reason)
                || "media_unavailable".equals(reason)
                || "no_media".equals(reason)
                || "message_not_found".equals(reason)) {
            throw new AdminNotFoundException(reason, "Sticker thumbnail unavailable (" + reason + ")");
        }
        if (upstreamStatus == 415 || "media_type_unsupported".equals(reason)) {
            return jsonError(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "Upstream rejected sticker thumbnail media type (" + reason + ")");
        }
        if (upstreamStatus == 503 || "adapter_unavailable".equals(reason)) {
            return jsonError(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "tg-cadence sticker media endpoint unavailable (" + reason + ")");
        }
        return jsonError(
                HttpStatus.BAD_GATEWAY,
                "Failed to fetch sticker thumbnail from tg-cadence (" + reason + ")");
    }

    private static ResponseEntity<Map<String, String>> jsonError(HttpStatus status, String message) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", message));
    }
}
