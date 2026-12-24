package com.impatient0.envoy;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.runner.PromptResourceLoader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Architectural ratchet enforcing {@code AGENTS.md} "Static report template & DTO nesting hygiene":
 *
 * <ul>
 *   <li>No {@code src/main/java} file embeds HTML, CSS, JS, or SVG document blocks
 *       ({@code <!DOCTYPE html}, {@code <html}, {@code <style}, {@code <script}, {@code <svg}).</li>
 *   <li>Every classpath resource under {@code src/main/resources/eval/**} loads non-empty via
 *       {@link PromptResourceLoader#loadClasspathResource(String)}.</li>
 * </ul>
 */
class InlineMarkupRatchetTest {

    private static final Path MAIN_JAVA_ROOT = Path.of("src/main/java");
    private static final Path EVAL_RESOURCES_ROOT = Path.of("src/main/resources/eval");

    private static final Pattern INLINE_MARKUP_TAG = Pattern.compile(
            "<!DOCTYPE\\s+html\\b|<(?:html|style|script|svg)(?=[\\s>/\"\\\\]|$)",
            Pattern.CASE_INSENSITIVE);

    @Test
    void mainJavaSourcesDoNotEmbedMarkupDocumentBlocks() throws IOException {
        assertThat(MAIN_JAVA_ROOT).as("Main Java source directory").isDirectory();

        List<String> violations = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(MAIN_JAVA_ROOT)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String relPath = MAIN_JAVA_ROOT.relativize(file).toString().replace('\\', '/');
                String source = stripCommentsPreservingStrings(Files.readString(file, StandardCharsets.UTF_8));
                Matcher matcher = INLINE_MARKUP_TAG.matcher(source);
                while (matcher.find()) {
                    int line = lineNumberAt(source, matcher.start());
                    violations.add(relPath + ":" + line + ": " + matcher.group());
                }
            }
        }

        assertThat(violations)
                .as("Inline HTML/CSS/JS/SVG document blocks are forbidden in src/main/java; move templates to src/main/resources/ (AGENTS.md)")
                .isEmpty();
    }

    @Test
    void evalClasspathTemplatesLoadNonEmpty() throws IOException {
        assertThat(EVAL_RESOURCES_ROOT).as("Eval resources directory").isDirectory();

        List<String> resourcePaths;
        try (Stream<Path> walk = Files.walk(EVAL_RESOURCES_ROOT)) {
            resourcePaths = walk.filter(Files::isRegularFile)
                    .sorted()
                    .map(p -> "eval/" + EVAL_RESOURCES_ROOT.relativize(p).toString().replace('\\', '/'))
                    .toList();
        }

        assertThat(resourcePaths)
                .as("Expected eval classpath templates under src/main/resources/eval/**")
                .isNotEmpty();

        for (String resourcePath : resourcePaths) {
            String content = PromptResourceLoader.loadClasspathResource(resourcePath);
            assertThat(content)
                    .as("Eval classpath template %s must load non-blank", resourcePath)
                    .isNotBlank();
        }
    }

    private static int lineNumberAt(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    /**
     * Replaces Java line/block/Javadoc comments with spaces while preserving newlines and string,
     * text-block, and char literal contents verbatim so inline markup inside literals is scanned
     * without false-positives from comments or generics.
     */
    private static String stripCommentsPreservingStrings(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int len = source.length();
        int i = 0;
        while (i < len) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < len) {
                char next = source.charAt(i + 1);
                if (next == '/') {
                    out.append("  ");
                    i += 2;
                    while (i < len && source.charAt(i) != '\n') {
                        out.append(' ');
                        i++;
                    }
                    continue;
                }
                if (next == '*') {
                    out.append("  ");
                    i += 2;
                    while (i < len) {
                        char cur = source.charAt(i);
                        if (cur == '*' && i + 1 < len && source.charAt(i + 1) == '/') {
                            out.append("  ");
                            i += 2;
                            break;
                        }
                        out.append(cur == '\n' ? '\n' : ' ');
                        i++;
                    }
                    continue;
                }
            }
            if (c == '"' && i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                out.append("\"\"\"");
                i += 3;
                while (i < len) {
                    char cur = source.charAt(i);
                    if (cur == '\\' && i + 1 < len) {
                        out.append(cur).append(source.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    if (cur == '"' && i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                        out.append("\"\"\"");
                        i += 3;
                        break;
                    }
                    out.append(cur);
                    i++;
                }
                continue;
            }
            if (c == '"') {
                out.append('"');
                i++;
                while (i < len) {
                    char cur = source.charAt(i);
                    if (cur == '\\' && i + 1 < len) {
                        out.append(cur).append(source.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    out.append(cur);
                    i++;
                    if (cur == '"') {
                        break;
                    }
                }
                continue;
            }
            if (c == '\'') {
                out.append('\'');
                i++;
                while (i < len) {
                    char cur = source.charAt(i);
                    if (cur == '\\' && i + 1 < len) {
                        out.append(cur).append(source.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    out.append(cur);
                    i++;
                    if (cur == '\'') {
                        break;
                    }
                }
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }
}
