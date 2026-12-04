package com.impatient0.envoy.media;

import java.io.IOException;
import java.nio.file.Path;

/**
 * SPI for extracting UTF-8 text from allowlisted documents inside {@code DOCS_JAIL_DIR} (ADR 0004 §1).
 * M3.1b provides {@link PlainTextJailedDocExtractor}; M4.1 can register PDFBox/POI extractors
 * ({@code .pdf}, {@code .docx}, {@code .xlsx}) without changing {@link JailedDocumentStore}.
 */
public interface JailedDocContentExtractor {

    /**
     * Returns whether this extractor supports the given lowercase file extension (including leading dot, e.g. {@code .md}).
     */
    boolean supportsExtension(String normalizedExtension);

    /**
     * Extracts text from a validated regular file, capped to {@code maxReadBytes}.
     */
    ExtractedDocContent extract(Path canonicalFile, int maxReadBytes) throws IOException;

    record ExtractedDocContent(String content, boolean truncated) {

        public ExtractedDocContent {
            content = content == null ? "" : content;
        }
    }
}
