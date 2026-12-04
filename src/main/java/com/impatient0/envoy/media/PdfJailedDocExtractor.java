package com.impatient0.envoy.media;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * Hardened Apache PDFBox 3 {@link JailedDocContentExtractor} for {@code .pdf} documents (ADR 0004 §1–2).
 */
public final class PdfJailedDocExtractor implements JailedDocContentExtractor {

    static final int MAX_PAGES = 500;

    @Override
    public boolean supportsExtension(String normalizedExtension) {
        if (normalizedExtension == null || normalizedExtension.isBlank()) {
            return false;
        }
        return ".pdf".equals(normalizedExtension.toLowerCase(Locale.ROOT));
    }

    @Override
    public ExtractedDocContent extract(Path canonicalFile, int maxReadBytes) throws IOException {
        Objects.requireNonNull(canonicalFile, "canonicalFile must not be null");
        if (maxReadBytes <= 0) {
            throw new IllegalArgumentException("maxReadBytes must be positive");
        }
        try (PDDocument document = Loader.loadPDF(canonicalFile.toFile())) {
            return extractFromDocument(document, maxReadBytes);
        } catch (RuntimeException ex) {
            throw new IOException("Failed to parse PDF document: " + ex.getMessage(), ex);
        }
    }

    public ExtractedDocContent extract(byte[] pdfBytes, int maxReadBytes) throws IOException {
        Objects.requireNonNull(pdfBytes, "pdfBytes must not be null");
        if (maxReadBytes <= 0) {
            throw new IllegalArgumentException("maxReadBytes must be positive");
        }
        try (PDDocument document = Loader.loadPDF(pdfBytes)) {
            return extractFromDocument(document, maxReadBytes);
        } catch (RuntimeException ex) {
            throw new IOException("Failed to parse PDF document: " + ex.getMessage(), ex);
        }
    }

    private static ExtractedDocContent extractFromDocument(PDDocument document, int maxReadBytes) throws IOException {
        int totalPages = document.getNumberOfPages();
        int pageLimit = Math.min(totalPages, MAX_PAGES);
        PDFTextStripper stripper = new PDFTextStripper();
        BoundedUtf8Writer writer = new BoundedUtf8Writer(maxReadBytes);
        for (int page = 1; page <= pageLimit && !writer.isTruncated(); page++) {
            stripper.setStartPage(page);
            stripper.setEndPage(page);
            stripper.writeText(document, writer);
        }
        if (!writer.isTruncated() && totalPages > pageLimit) {
            writer.markTruncated();
        }
        return new ExtractedDocContent(writer.content(), writer.isTruncated());
    }

    /**
     * UTF-8 byte-bounded {@link Writer} that stops cleanly at full Unicode codepoint boundaries
     * without splitting multi-byte UTF-8 sequences or UTF-16 surrogate pairs.
     */
    static final class BoundedUtf8Writer extends Writer {

        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final int maxBytes;
        private boolean truncated;
        private char pendingHighSurrogate;

        BoundedUtf8Writer(int maxBytes) {
            if (maxBytes <= 0) {
                throw new IllegalArgumentException("maxBytes must be positive");
            }
            this.maxBytes = maxBytes;
        }

        @Override
        public void write(String str) {
            if (str != null && !str.isEmpty()) {
                write(str, 0, str.length());
            }
        }

        @Override
        public void write(String str, int off, int len) {
            Objects.checkFromIndexSize(off, len, str.length());
            if (truncated) {
                return;
            }
            int end = off + len;
            for (int i = off; i < end; i++) {
                if (!appendChar(str.charAt(i))) {
                    truncated = true;
                    return;
                }
            }
        }

        @Override
        public void write(char[] cbuf, int off, int len) {
            Objects.checkFromIndexSize(off, len, cbuf.length);
            if (truncated) {
                return;
            }
            int end = off + len;
            for (int i = off; i < end; i++) {
                if (!appendChar(cbuf[i])) {
                    truncated = true;
                    return;
                }
            }
        }

        private boolean appendChar(char c) {
            if (pendingHighSurrogate != 0) {
                char high = pendingHighSurrogate;
                pendingHighSurrogate = 0;
                if (Character.isLowSurrogate(c)) {
                    return appendCodePoint(Character.toCodePoint(high, c));
                }
            }
            if (Character.isHighSurrogate(c)) {
                pendingHighSurrogate = c;
                return true;
            }
            if (Character.isLowSurrogate(c)) {
                return true;
            }
            return appendCodePoint(c);
        }

        void writeLine(String line) {
            if (truncated || line == null) {
                return;
            }
            if (out.size() > 0) {
                if (!appendCodePoint('\n')) {
                    truncated = true;
                    return;
                }
            }
            write(line);
        }

        boolean isTruncated() {
            return truncated;
        }

        void markTruncated() {
            this.truncated = true;
        }

        String content() {
            return out.toString(StandardCharsets.UTF_8);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}

        private boolean appendCodePoint(int cp) {
            int needed;
            if (cp < 0x80) {
                needed = 1;
            } else if (cp < 0x800) {
                needed = 2;
            } else if (cp < 0x10000) {
                needed = 3;
            } else {
                needed = 4;
            }
            if (out.size() + needed > maxBytes) {
                return false;
            }
            if (needed == 1) {
                out.write(cp);
            } else if (needed == 2) {
                out.write(0xC0 | (cp >> 6));
                out.write(0x80 | (cp & 0x3F));
            } else if (needed == 3) {
                out.write(0xE0 | (cp >> 12));
                out.write(0x80 | ((cp >> 6) & 0x3F));
                out.write(0x80 | (cp & 0x3F));
            } else {
                out.write(0xF0 | (cp >> 18));
                out.write(0x80 | ((cp >> 12) & 0x3F));
                out.write(0x80 | ((cp >> 6) & 0x3F));
                out.write(0x80 | (cp & 0x3F));
            }
            return true;
        }
    }
}
