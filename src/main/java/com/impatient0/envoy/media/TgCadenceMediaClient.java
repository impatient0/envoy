package com.impatient0.envoy.media;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authenticated streaming client for {@code tg-cadence} {@code GET /media/dialog/{msg_id}} and
 * {@code ?thumb_only=true} using single-chat Bearer capability tokens (ADR 0002 §2, ADR 0004 §2).
 */
public class TgCadenceMediaClient {

    private static final int READ_BUFFER_SIZE = 8192;
    private static final int MAX_ERROR_BODY_BYTES = 4096;
    private static final Pattern FILENAME_STAR_PATTERN =
            Pattern.compile("filename\\*=([^;]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILENAME_QUOTED_PATTERN =
            Pattern.compile("filename=\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILENAME_PLAIN_PATTERN =
            Pattern.compile("filename=([^;\\s]+)", Pattern.CASE_INSENSITIVE);

    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final String fallbackBaseUrl;
    private final Duration downloadTimeout;
    private final long maxBytes;

    public TgCadenceMediaClient(
            HttpClient httpClient,
            JsonMapper jsonMapper,
            String fallbackBaseUrl,
            Duration downloadTimeout,
            long maxBytes) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.fallbackBaseUrl = (fallbackBaseUrl == null || fallbackBaseUrl.isBlank())
                ? "http://127.0.0.1:8765"
                : stripTrailingSlashes(fallbackBaseUrl.strip());
        this.downloadTimeout = (downloadTimeout == null || downloadTimeout.isNegative() || downloadTimeout.isZero())
                ? Duration.ofSeconds(15)
                : downloadTimeout;
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        this.maxBytes = maxBytes;
    }

    public DownloadedMedia download(
            String dialogMcpUrl,
            String dialogMcpToken,
            long msgId,
            boolean thumbOnly)
            throws InterruptedException {
        if (msgId < 1) {
            throw new IllegalArgumentException("msgId must be positive");
        }
        if (dialogMcpToken == null || dialogMcpToken.isBlank()) {
            throw new MediaDownloadException(0, "missing_token", false, "dialogMcpToken must not be blank");
        }

        String baseUrl = deriveBaseUrl(dialogMcpUrl, fallbackBaseUrl);
        String endpointPath = "/media/dialog/" + msgId;
        String url = baseUrl + endpointPath + (thumbOnly ? "?thumb_only=true" : "");
        return executeDownload(url, dialogMcpToken.strip(), "msg_id=" + msgId, endpointPath);
    }

    /**
     * Downloads a sticker or static preview thumbnail keyed by connector-opaque {@code sticker_id}
     * via {@code GET /media/sticker/{sticker_id}} using a multi-chat {@code ro} or {@code control}
     * Bearer token (Cadence Protocol {@code v1.8}, ADR 0013 §1.4).
     */
    public DownloadedMedia downloadSticker(
            String roOrControlToken,
            String stickerId,
            boolean thumbOnly)
            throws InterruptedException {
        String validStickerId = validateStickerId(stickerId);
        if (roOrControlToken == null || roOrControlToken.isBlank()) {
            throw new MediaDownloadException(0, "missing_token", false, "roOrControlToken must not be blank");
        }
        String encodedStickerId = URLEncoder.encode(validStickerId, StandardCharsets.UTF_8)
                .replace("+", "%20");
        String endpointPath = "/media/sticker/" + encodedStickerId;
        String url = fallbackBaseUrl + endpointPath + (thumbOnly ? "?thumb_only=true" : "");
        return executeDownload(url, roOrControlToken.strip(), "sticker_id=" + validStickerId, endpointPath);
    }

    public static String validateStickerId(String stickerId) {
        if (stickerId == null || stickerId.isBlank()) {
            throw new IllegalArgumentException("stickerId must not be blank");
        }
        if (".".equals(stickerId) || "..".equals(stickerId) || stickerId.contains("..")) {
            throw new IllegalArgumentException("stickerId must not contain '..'");
        }
        for (int i = 0; i < stickerId.length(); i++) {
            char ch = stickerId.charAt(i);
            if (ch == '/' || ch == '\\' || Character.isWhitespace(ch) || Character.isISOControl(ch)) {
                throw new IllegalArgumentException("stickerId contains disallowed characters");
            }
        }
        return stickerId;
    }

    private DownloadedMedia executeDownload(
            String url,
            String bearerToken,
            String targetLabel,
            String endpointPath)
            throws InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(downloadTimeout)
                .header("Authorization", "Bearer " + bearerToken)
                .GET()
                .build();

        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException ex) {
            throw new MediaDownloadException(
                    0,
                    "transport_error",
                    false,
                    "Failed to download media for " + targetLabel + ": " + ex.getMessage(),
                    ex);
        }

        try (InputStream bodyStream = response.body()) {
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                byte[] errBytes = readUpTo(bodyStream, MAX_ERROR_BODY_BYTES);
                String errText = new String(errBytes, StandardCharsets.UTF_8);
                String errCode = extractErrorCode(errText, status);
                boolean oversized = status == 413 || "media_too_large".equals(errCode);
                throw new MediaDownloadException(
                        status,
                        errCode,
                        oversized,
                        "tg-cadence " + endpointPath + " returned HTTP " + status + " (" + errCode + ")");
            }

            HttpHeaders headers = response.headers();
            Long contentLength = parseContentLength(headers);
            if (contentLength != null && contentLength > maxBytes) {
                throw new MediaDownloadException(
                        413,
                        "media_too_large",
                        true,
                        "Media Content-Length " + contentLength + " exceeds download byte cap " + maxBytes);
            }

            byte[] bytes = readBounded(bodyStream, maxBytes, targetLabel);
            String mimeType = normalizeMimeType(headers.firstValue("Content-Type").orElse(null));
            String mediaType = headers.firstValue("X-Tg-Cadence-Media-Type")
                    .map(String::strip)
                    .filter(s -> !s.isEmpty())
                    .orElse(null);
            boolean isThumb = headers.firstValue("X-Tg-Cadence-Thumb")
                    .map(v -> "true".equalsIgnoreCase(v.strip()))
                    .orElse(false);
            String fileName = parseContentDispositionFileName(
                    headers.firstValue("Content-Disposition").orElse(null));

            return new DownloadedMedia(bytes, mimeType, mediaType, fileName, isThumb);
        } catch (IOException ex) {
            throw new MediaDownloadException(
                    0,
                    "stream_read_error",
                    false,
                    "Failed reading media stream for " + targetLabel + ": " + ex.getMessage(),
                    ex);
        }
    }

    static String deriveBaseUrl(String dialogMcpUrl, String fallbackBaseUrl) {
        if (dialogMcpUrl == null || dialogMcpUrl.isBlank()) {
            return stripTrailingSlashes(fallbackBaseUrl);
        }
        String clean = stripTrailingSlashes(dialogMcpUrl.strip());
        if (clean.endsWith("/mcp/dialog")) {
            clean = clean.substring(0, clean.length() - "/mcp/dialog".length());
        }
        clean = stripTrailingSlashes(clean);
        return clean.isEmpty() ? stripTrailingSlashes(fallbackBaseUrl) : clean;
    }

    private static String stripTrailingSlashes(String value) {
        String s = value;
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static Long parseContentLength(HttpHeaders headers) {
        String raw = headers.firstValue("Content-Length").orElse(null);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long len = Long.parseLong(raw.strip());
            return len >= 0 ? len : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static byte[] readBounded(InputStream in, long maxBytes, String targetLabel) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[READ_BUFFER_SIZE];
        long total = 0L;
        while (true) {
            int maxToRead = (int) Math.min(buffer.length, (maxBytes - total) + 1);
            int read = in.read(buffer, 0, maxToRead);
            if (read < 0) {
                break;
            }
            total += read;
            if (total > maxBytes) {
                throw new MediaDownloadException(
                        413,
                        "media_too_large",
                        true,
                        "Media stream for " + targetLabel + " exceeded download byte cap " + maxBytes);
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static byte[] readUpTo(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int remaining = maxBytes;
        while (remaining > 0) {
            int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
            if (read < 0) {
                break;
            }
            out.write(buffer, 0, read);
            remaining -= read;
        }
        return out.toByteArray();
    }

    private String extractErrorCode(String body, int status) {
        if (body != null && !body.isBlank()) {
            try {
                JsonNode node = jsonMapper.readTree(body);
                JsonNode err = node.get("error");
                if (err != null && !err.isNull() && !err.asString().isBlank()) {
                    return err.asString().strip().toLowerCase(Locale.ROOT);
                }
            } catch (JacksonException ignored) {
                // Non-JSON error body.
            }
        }
        return status == 413 ? "media_too_large" : "http_" + status;
    }

    static String normalizeMimeType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return "application/octet-stream";
        }
        String lower = contentType.strip().toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        String base = (semi >= 0 ? lower.substring(0, semi) : lower).strip();
        return base.isEmpty() ? "application/octet-stream" : base;
    }

    static String parseContentDispositionFileName(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        Matcher star = FILENAME_STAR_PATTERN.matcher(header);
        if (star.find()) {
            String rawVal = star.group(1).strip();
            if (rawVal.startsWith("\"") && rawVal.endsWith("\"") && rawVal.length() >= 2) {
                rawVal = rawVal.substring(1, rawVal.length() - 1);
            }
            int firstQuote = rawVal.indexOf('\'');
            int secondQuote = firstQuote >= 0 ? rawVal.indexOf('\'', firstQuote + 1) : -1;
            String encoded = secondQuote >= 0 ? rawVal.substring(secondQuote + 1) : rawVal;
            try {
                String decoded = URLDecoder.decode(encoded, StandardCharsets.UTF_8);
                String safe = sanitizeFileName(decoded);
                if (safe != null) {
                    return safe;
                }
            } catch (IllegalArgumentException ignored) {
                // Fall back to plain filename parameter.
            }
        }
        Matcher quoted = FILENAME_QUOTED_PATTERN.matcher(header);
        if (quoted.find()) {
            String safe = sanitizeFileName(quoted.group(1));
            if (safe != null) {
                return safe;
            }
        }
        Matcher plain = FILENAME_PLAIN_PATTERN.matcher(header);
        if (plain.find()) {
            return sanitizeFileName(plain.group(1));
        }
        return null;
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String stripped = raw.strip();
        int lastSlash = Math.max(stripped.lastIndexOf('/'), stripped.lastIndexOf('\\'));
        String base = lastSlash >= 0 ? stripped.substring(lastSlash + 1).strip() : stripped;
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            return null;
        }
        return base;
    }

    public record DownloadedMedia(
            byte[] bytes,
            String mimeType,
            String mediaType,
            String fileName,
            boolean isThumb) {

        public DownloadedMedia {
            bytes = bytes == null ? new byte[0] : bytes;
            mimeType = (mimeType == null || mimeType.isBlank()) ? "application/octet-stream" : mimeType;
        }

        public DownloadedMedia(byte[] bytes, String mimeType, String fileName, boolean isThumb) {
            this(bytes, mimeType, null, fileName, isThumb);
        }
    }

    public static final class MediaDownloadException extends RuntimeException {
        private final int statusCode;
        private final String reason;
        private final boolean oversized;

        public MediaDownloadException(int statusCode, String reason, boolean oversized, String message) {
            super(message);
            this.statusCode = statusCode;
            this.reason = reason == null ? "download_failed" : reason;
            this.oversized = oversized;
        }

        public MediaDownloadException(
                int statusCode, String reason, boolean oversized, String message, Throwable cause) {
            super(message, cause);
            this.statusCode = statusCode;
            this.reason = reason == null ? "download_failed" : reason;
            this.oversized = oversized;
        }

        public int statusCode() {
            return statusCode;
        }

        public String reason() {
            return reason;
        }

        public boolean oversized() {
            return oversized;
        }
    }
}
