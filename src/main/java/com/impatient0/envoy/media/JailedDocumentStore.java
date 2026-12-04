package com.impatient0.envoy.media;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Read-only, symlink-rejecting canonical directory jail for {@code DOCS_JAIL_DIR} (ADR 0004 §1).
 * Delegates file content extraction to pluggable {@link JailedDocContentExtractor} implementations.
 */
public final class JailedDocumentStore {

    private static final Logger log = LoggerFactory.getLogger(JailedDocumentStore.class);

    private final String configuredRootDir;
    private final int maxDepth;
    private final int maxFiles;
    private final int maxReadBytes;
    private final List<JailedDocContentExtractor> extractors;

    public JailedDocumentStore(ToolsProperties.DocsJail config, List<JailedDocContentExtractor> extractors) {
        Objects.requireNonNull(config, "config must not be null");
        this.configuredRootDir = config.getRootDir();
        this.maxDepth = config.getMaxDepth();
        this.maxFiles = config.getMaxFiles();
        this.maxReadBytes = config.getMaxReadBytes();
        this.extractors = (extractors == null || extractors.isEmpty())
                ? List.of(new PlainTextJailedDocExtractor())
                : List.copyOf(extractors);
    }

    public JailedDocumentStore(ToolsProperties.DocsJail config) {
        this(config, List.of(new PlainTextJailedDocExtractor()));
    }

    public static JailedDocumentStore disabled() {
        return new JailedDocumentStore(new ToolsProperties.DocsJail(), List.of());
    }

    /**
     * Returns {@code true} only when {@code DOCS_JAIL_DIR} is configured, exists, is a directory,
     * is not a symlink, and canonicalizes cleanly via {@link Path#toRealPath}.
     */
    public boolean isAvailable() {
        return resolveValidatedRoot().isPresent();
    }

    public JailedDocListResult listDocs() {
        Path realRoot = resolveValidatedRoot()
                .orElseThrow(() -> new JailedDocumentException("Document jail is not configured or unavailable"));

        List<JailedDocEntry> collected = new ArrayList<>();
        try {
            Files.walkFileTree(realRoot, EnumSet.noneOf(FileVisitOption.class), maxDepth, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (Files.isSymbolicLink(dir) || attrs.isSymbolicLink()) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (!dir.equals(realRoot)) {
                        Path fileName = dir.getFileName();
                        if (fileName == null || fileName.toString().startsWith(".")) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (!resolvesInsideRoot(realRoot, dir)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (Files.isSymbolicLink(file) || attrs.isSymbolicLink()) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (attrs.isDirectory() || !attrs.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path rel = realRoot.relativize(file);
                    if (hasHiddenSegment(rel)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path fileName = file.getFileName();
                    String ext = fileName == null ? "" : extractExtension(fileName.toString());
                    if (findExtractor(ext).isEmpty()) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (!resolvesInsideRoot(realRoot, file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    collected.add(new JailedDocEntry(normalizeRelativePath(rel), attrs.size()));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    log.debug("Skipping unreadable entry in document jail: {}", exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            throw new JailedDocumentException("Failed to list document jail", ex);
        }

        collected.sort(Comparator.comparing(JailedDocEntry::path));
        boolean truncated = collected.size() > maxFiles;
        List<JailedDocEntry> bounded = truncated ? collected.subList(0, maxFiles) : collected;
        return new JailedDocListResult(List.copyOf(bounded), truncated);
    }

    public JailedDocReadResult readDoc(String rawPath) {
        Path realRoot = resolveValidatedRoot()
                .orElseThrow(() -> new JailedDocumentException("Document jail is not configured or unavailable"));

        List<String> segments = validateAndSplitRelativePath(rawPath);
        String normalizedPath = String.join("/", segments);

        // ADR 0004 §1: walk segment-by-segment with NOFOLLOW_LINKS to reject intermediate or leaf symlinks.
        Path current = realRoot;
        for (int i = 0; i < segments.size(); i++) {
            current = current.resolve(segments.get(i));
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new JailedDocumentException("Document not found: " + normalizedPath);
            }
            if (Files.isSymbolicLink(current)) {
                throw new JailedDocumentException("Symbolic links are not permitted in document jail: " + normalizedPath);
            }
            if (i < segments.size() - 1 && !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new JailedDocumentException("Invalid directory segment in document path: " + normalizedPath);
            }
        }

        if (!Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)) {
            throw new JailedDocumentException("Document path is not a regular file: " + normalizedPath);
        }

        Path canonicalTarget;
        try {
            canonicalTarget = current.toRealPath();
        } catch (IOException ex) {
            throw new JailedDocumentException("Failed to canonicalize document path: " + normalizedPath, ex);
        }
        if (!canonicalTarget.startsWith(realRoot) || canonicalTarget.equals(realRoot)) {
            throw new JailedDocumentException("Document path escapes jail root: " + normalizedPath);
        }

        String ext = extractExtension(segments.getLast());
        JailedDocContentExtractor extractor = findExtractor(ext)
                .orElseThrow(() -> new JailedDocumentException(
                        "Unsupported document format: " + (ext.isEmpty() ? "<none>" : ext)));

        JailedDocContentExtractor.ExtractedDocContent extracted;
        try {
            extracted = extractor.extract(canonicalTarget, maxReadBytes);
        } catch (IOException ex) {
            throw new JailedDocumentException("Failed to read document: " + normalizedPath, ex);
        }

        String framed = formatOwnerReferenceDocument(normalizedPath, extracted.content(), extracted.truncated(), maxReadBytes);
        return new JailedDocReadResult(normalizedPath, framed, extracted.truncated());
    }

    Optional<Path> resolveValidatedRoot() {
        if (configuredRootDir == null || configuredRootDir.isBlank() || configuredRootDir.indexOf('\0') >= 0) {
            return Optional.empty();
        }
        try {
            Path configured = Path.of(configuredRootDir).toAbsolutePath().normalize();
            if (!Files.exists(configured, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(configured)
                    || !Files.isDirectory(configured, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
            Path realRoot = configured.toRealPath();
            if (Files.isSymbolicLink(realRoot) || !Files.isDirectory(realRoot, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
            return Optional.of(realRoot);
        } catch (RuntimeException | IOException ex) {
            log.debug("Document jail root is unavailable: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private Optional<JailedDocContentExtractor> findExtractor(String normalizedExtension) {
        if (normalizedExtension == null || normalizedExtension.isEmpty()) {
            return Optional.empty();
        }
        for (JailedDocContentExtractor extractor : extractors) {
            if (extractor.supportsExtension(normalizedExtension)) {
                return Optional.of(extractor);
            }
        }
        return Optional.empty();
    }

    private static List<String> validateAndSplitRelativePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new JailedDocumentException("path is required");
        }
        if (rawPath.indexOf('\0') >= 0) {
            throw new JailedDocumentException("Invalid document path: NUL byte is not permitted");
        }
        if (rawPath.indexOf('\\') >= 0) {
            throw new JailedDocumentException("Invalid document path: backslash is not permitted");
        }
        if (rawPath.startsWith("/") || Path.of(rawPath).isAbsolute()) {
            throw new JailedDocumentException("Absolute paths are not permitted");
        }
        String[] rawSegments = rawPath.split("/", -1);
        List<String> segments = new ArrayList<>(rawSegments.length);
        for (String segment : rawSegments) {
            if (segment.isEmpty()) {
                throw new JailedDocumentException("Invalid document path: empty path segment");
            }
            if (".".equals(segment) || "..".equals(segment)) {
                throw new JailedDocumentException("Path traversal segments are not permitted");
            }
            if (segment.startsWith(".")) {
                throw new JailedDocumentException("Hidden dotfiles and dot-directories are not permitted");
            }
            segments.add(segment);
        }
        return List.copyOf(segments);
    }

    private static boolean hasHiddenSegment(Path relativePath) {
        for (Path segment : relativePath) {
            if (segment.toString().startsWith(".")) {
                return true;
            }
        }
        return false;
    }

    private static boolean resolvesInsideRoot(Path realRoot, Path candidate) {
        try {
            Path resolved = candidate.toRealPath();
            return resolved.startsWith(realRoot) && !resolved.equals(realRoot);
        } catch (IOException ex) {
            return false;
        }
    }

    private static String normalizeRelativePath(Path relativePath) {
        List<String> parts = new ArrayList<>(relativePath.getNameCount());
        for (Path segment : relativePath) {
            parts.add(segment.toString());
        }
        return String.join("/", parts);
    }

    private static String extractExtension(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static String formatOwnerReferenceDocument(
            String normalizedPath, String content, boolean truncated, int maxReadBytes) {
        StringBuilder sb = new StringBuilder();
        sb.append("<owner_reference_document path=\"")
                .append(escapeXmlAttr(normalizedPath))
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
        sb.append("</owner_reference_document>");
        return sb.toString();
    }

    private static String escapeXmlAttr(String raw) {
        return raw.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    public record JailedDocEntry(
            @JsonProperty("path") String path,
            @JsonProperty("size_bytes") long sizeBytes) {}

    public record JailedDocListResult(
            @JsonProperty("documents") List<JailedDocEntry> documents,
            @JsonProperty("truncated") boolean truncated) {

        public JailedDocListResult {
            documents = documents == null ? List.of() : List.copyOf(documents);
        }
    }

    public record JailedDocReadResult(
            @JsonProperty("path") String path,
            @JsonProperty("content") String framedContent,
            @JsonProperty("truncated") boolean truncated) {}
}
