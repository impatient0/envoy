package com.impatient0.envoy.media;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * M3.1b UTF-8 plain-text {@link JailedDocContentExtractor} supporting {@code .md}, {@code .txt}, {@code .csv},
 * {@code .json}, {@code .yaml}, and {@code .yml}.
 */
public final class PlainTextJailedDocExtractor implements JailedDocContentExtractor {

    public static final Set<String> SUPPORTED_EXTENSIONS =
            Set.of(".md", ".txt", ".csv", ".json", ".yaml", ".yml");

    @Override
    public boolean supportsExtension(String normalizedExtension) {
        if (normalizedExtension == null || normalizedExtension.isBlank()) {
            return false;
        }
        return SUPPORTED_EXTENSIONS.contains(normalizedExtension.toLowerCase(Locale.ROOT));
    }

    @Override
    public ExtractedDocContent extract(Path canonicalFile, int maxReadBytes) throws IOException {
        Objects.requireNonNull(canonicalFile, "canonicalFile must not be null");
        if (maxReadBytes <= 0) {
            throw new IllegalArgumentException("maxReadBytes must be positive");
        }
        byte[] buffer;
        try (InputStream in = Files.newInputStream(canonicalFile)) {
            buffer = in.readNBytes(maxReadBytes + 1);
        }
        boolean truncated = buffer.length > maxReadBytes;
        int byteLimit = truncated ? trimIncompleteUtf8Tail(buffer, maxReadBytes) : buffer.length;
        String text = new String(buffer, 0, byteLimit, StandardCharsets.UTF_8);
        return new ExtractedDocContent(text, truncated);
    }

    /**
     * Avoids splitting a valid trailing multi-byte UTF-8 sequence when capping to {@code maxBytes}.
     */
    static int trimIncompleteUtf8Tail(byte[] utf8Bytes, int maxBytes) {
        if (maxBytes <= 0) {
            return 0;
        }
        int limit = Math.min(maxBytes, utf8Bytes.length);
        int pos = limit - 1;
        int continuationCount = 0;
        while (pos >= 0 && (utf8Bytes[pos] & 0xC0) == 0x80 && continuationCount < 3) {
            pos--;
            continuationCount++;
        }
        if (pos < 0) {
            return limit;
        }
        int lead = utf8Bytes[pos] & 0xFF;
        int expectedLen;
        if ((lead & 0x80) == 0) {
            expectedLen = 1;
        } else if ((lead & 0xE0) == 0xC0) {
            expectedLen = 2;
        } else if ((lead & 0xF0) == 0xE0) {
            expectedLen = 3;
        } else if ((lead & 0xF8) == 0xF0) {
            expectedLen = 4;
        } else {
            return limit;
        }
        return (pos + expectedLen > limit) ? pos : limit;
    }
}
