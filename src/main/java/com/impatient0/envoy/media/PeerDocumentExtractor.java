package com.impatient0.envoy.media;

import com.impatient0.envoy.policy.MediaRules;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Extracts bounded text from untrusted peer-sent documents ({@code .pdf}, {@code .docx}, {@code .xlsx},
 * {@code .txt}, {@code .md}, {@code .csv}) and wraps output in {@code <untrusted_peer_document>} delimiters
 * with explicit truncation notices (ADR 0004 §2).
 */
public final class PeerDocumentExtractor {

    public static final Set<String> SUPPORTED_EXTENSIONS =
            Set.of(".pdf", ".docx", ".xlsx", ".txt", ".md", ".csv");

    private static final Map<String, String> MIME_TO_EXTENSION = Map.of(
            "application/pdf", ".pdf",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document", ".docx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", ".xlsx",
            "text/plain", ".txt",
            "text/markdown", ".md",
            "text/csv", ".csv");

    private static final String GENERIC_OCTET_STREAM = "application/octet-stream";
    private static final Pattern CLOSING_TAG_PATTERN =
            Pattern.compile("</untrusted_peer_document", Pattern.CASE_INSENSITIVE);

    private final PdfJailedDocExtractor pdfExtractor;
    private final OfficeJailedDocExtractor officeExtractor;
    private final int defaultMaxReadBytes;

    public PeerDocumentExtractor() {
        this(new PdfJailedDocExtractor(), new OfficeJailedDocExtractor(), 65536);
    }

    public PeerDocumentExtractor(
            PdfJailedDocExtractor pdfExtractor,
            OfficeJailedDocExtractor officeExtractor,
            int defaultMaxReadBytes) {
        this.pdfExtractor = Objects.requireNonNull(pdfExtractor, "pdfExtractor must not be null");
        this.officeExtractor = Objects.requireNonNull(officeExtractor, "officeExtractor must not be null");
        if (defaultMaxReadBytes <= 0) {
            throw new IllegalArgumentException("defaultMaxReadBytes must be positive");
        }
        this.defaultMaxReadBytes = defaultMaxReadBytes;
    }

    public boolean supports(String fileName, String mimeType) {
        try {
            resolveExtension(fileName, mimeType);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public PeerDocumentExtraction extract(byte[] bytes, String fileName, String mimeType) throws IOException {
        return extract(bytes, fileName, mimeType, defaultMaxReadBytes);
    }

    public PeerDocumentExtraction extract(
            byte[] bytes, String fileName, String mimeType, int maxReadBytes) throws IOException {
        Objects.requireNonNull(bytes, "bytes must not be null");
        if (maxReadBytes <= 0) {
            throw new IllegalArgumentException("maxReadBytes must be positive");
        }
        String ext = resolveExtension(fileName, mimeType);
        JailedDocContentExtractor.ExtractedDocContent extracted = switch (ext) {
            case ".pdf" -> pdfExtractor.extract(bytes, maxReadBytes);
            case ".docx" -> officeExtractor.extractDocx(bytes, maxReadBytes);
            case ".xlsx" -> officeExtractor.extractXlsx(bytes, maxReadBytes);
            case ".txt", ".md", ".csv" -> extractPlainUtf8(bytes, maxReadBytes);
            default -> throw new IllegalArgumentException("Unsupported peer document extension: " + ext);
        };

        String safeFileName = sanitizeDisplayFileName(fileName, ext);
        String sanitizedBody = neutralizeClosingTag(extracted.content());
        String framed = formatUntrustedPeerDocument(safeFileName, sanitizedBody, extracted.truncated(), maxReadBytes);
        return new PeerDocumentExtraction(safeFileName, sanitizedBody, framed, extracted.truncated());
    }

    private static JailedDocContentExtractor.ExtractedDocContent extractPlainUtf8(byte[] bytes, int maxReadBytes) {
        boolean truncated = bytes.length > maxReadBytes;
        int limit = truncated ? PlainTextJailedDocExtractor.trimIncompleteUtf8Tail(bytes, maxReadBytes) : bytes.length;
        String text = new String(bytes, 0, limit, StandardCharsets.UTF_8);
        return new JailedDocContentExtractor.ExtractedDocContent(text, truncated);
    }

    private static String resolveExtension(String fileName, String mimeType) {
        String ext = extractExtension(fileName);
        String baseMime = extractBaseMime(mimeType);
        if (!ext.isEmpty() && MediaRules.DANGEROUS_EXTENSIONS.contains(ext)) {
            throw new IllegalArgumentException("Dangerous peer document extension rejected: " + ext);
        }
        if (!baseMime.isEmpty() && MediaRules.DANGEROUS_MIME_TYPES.contains(baseMime)) {
            throw new IllegalArgumentException("Dangerous peer document MIME type rejected: " + baseMime);
        }
        if (!ext.isEmpty()) {
            if (!SUPPORTED_EXTENSIONS.contains(ext)) {
                throw new IllegalArgumentException("Unsupported peer document extension: " + ext);
            }
            if (!baseMime.isEmpty() && !GENERIC_OCTET_STREAM.equals(baseMime)) {
                String expectedExtForMime = MIME_TO_EXTENSION.get(baseMime);
                if (expectedExtForMime == null) {
                    throw new IllegalArgumentException("Unsupported peer document MIME type: " + baseMime);
                }
            }
            return ext;
        }
        if (!baseMime.isEmpty()) {
            String mapped = MIME_TO_EXTENSION.get(baseMime);
            if (mapped != null) {
                return mapped;
            }
        }
        throw new IllegalArgumentException("Unsupported or missing peer document format");
    }

    private static String sanitizeDisplayFileName(String fileName, String fallbackExtension) {
        if (fileName == null || fileName.isBlank()) {
            return "document" + fallbackExtension;
        }
        String trimmed = fileName.strip();
        int lastSlash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String base = lastSlash >= 0 ? trimmed.substring(lastSlash + 1) : trimmed;
        return base.isBlank() ? "document" + fallbackExtension : base;
    }

    private static String neutralizeClosingTag(String content) {
        if (content == null || content.isEmpty()) {
            return "";
        }
        return CLOSING_TAG_PATTERN.matcher(content).replaceAll("&lt;/untrusted_peer_document");
    }

    private static String formatUntrustedPeerDocument(
            String fileName, String content, boolean truncated, int maxReadBytes) {
        StringBuilder sb = new StringBuilder();
        sb.append("<untrusted_peer_document file_name=\"")
                .append(escapeXmlAttr(fileName))
                .append("\">\n")
                .append(content);
        if (truncated) {
            if (!content.isEmpty() && !content.endsWith("\n")) {
                sb.append('\n');
            }
            sb.append("[TRUNCATED: document exceeded ").append(maxReadBytes).append(" byte limit]");
        }
        if (sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
        sb.append("</untrusted_peer_document>");
        return sb.toString();
    }

    private static String extractExtension(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "";
        }
        String trimmed = fileName.trim().toLowerCase(Locale.ROOT);
        int lastSlash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String baseName = lastSlash >= 0 ? trimmed.substring(lastSlash + 1) : trimmed;
        int dot = baseName.lastIndexOf('.');
        if (dot <= 0 || dot == baseName.length() - 1) {
            return "";
        }
        return baseName.substring(dot);
    }

    private static String extractBaseMime(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            return "";
        }
        String lower = mimeType.trim().toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        return (semi >= 0 ? lower.substring(0, semi) : lower).trim();
    }

    private static String escapeXmlAttr(String raw) {
        return raw.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\r", " ")
                .replace("\n", " ");
    }

    public record PeerDocumentExtraction(
            String fileName,
            String rawText,
            String framedContent,
            boolean truncated) {}
}
