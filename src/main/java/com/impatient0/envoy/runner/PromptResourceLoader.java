package com.impatient0.envoy.runner;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;

/**
 * Loads baked-in runtime mechanics ({@code prompts/dm-runtime-rules.md}) and resolves the Block 1
 * Owner Profile dynamically via {@link OwnerProfileService} in Spring runtime or statically from
 * disk/fixtures in offline evaluation and unit tests (ADR 0003 §1, ADR 0019 §1).
 */
public final class PromptResourceLoader {

    public static final String RUNTIME_RULES_CLASSPATH = "prompts/dm-runtime-rules.md";
    public static final String SOURCE_SQLITE = "sqlite";
    public static final String SOURCE_FILE = "file";
    public static final String SOURCE_EMPTY = "empty";

    private static final Logger log = LoggerFactory.getLogger(PromptResourceLoader.class);

    private final String runtimeRules;
    private final Supplier<ResolvedOwnerProfile> ownerProfileSupplier;

    public PromptResourceLoader(
            String runtimeRules, Supplier<ResolvedOwnerProfile> ownerProfileSupplier) {
        this.runtimeRules = Objects.requireNonNull(runtimeRules, "runtimeRules must not be null").trim();
        this.ownerProfileSupplier = Objects.requireNonNull(
                ownerProfileSupplier, "ownerProfileSupplier must not be null");
    }

    public static PromptResourceLoader forStatic(String runtimeRules, String ownerProfile) {
        String trimmed = ownerProfile == null ? "" : ownerProfile.trim();
        String source = trimmed.isEmpty() ? SOURCE_EMPTY : SOURCE_FILE;
        ResolvedOwnerProfile resolved = new ResolvedOwnerProfile(trimmed, source);
        return new PromptResourceLoader(runtimeRules, () -> resolved);
    }

    public static PromptResourceLoader loadFromConfig(String ownerProfilePath) {
        String rules = loadClasspathResource(RUNTIME_RULES_CLASSPATH);
        String profile = loadOptionalFile(ownerProfilePath);
        return forStatic(rules, profile);
    }

    public PromptResourceLoader withSqliteOwnerProfileOverride(String sqliteOverrideText) {
        ResolvedOwnerProfile resolved = new ResolvedOwnerProfile(sqliteOverrideText, SOURCE_SQLITE);
        return new PromptResourceLoader(runtimeRules, () -> resolved);
    }

    public String runtimeRules() {
        return runtimeRules;
    }

    public ResolvedOwnerProfile resolveOwnerProfile() {
        return Objects.requireNonNull(
                ownerProfileSupplier.get(), "ownerProfileSupplier must not return null");
    }

    public String ownerProfile() {
        return resolveOwnerProfile().content();
    }

    public String ownerProfileSource() {
        return resolveOwnerProfile().source();
    }

    public static String loadClasspathResource(String location) {
        if (location == null || location.isBlank()) {
            throw new IllegalArgumentException("location must not be blank");
        }
        ClassPathResource resource = new ClassPathResource(location);
        if (!resource.exists()) {
            throw new IllegalStateException("Missing required classpath prompt resource: " + location);
        }
        try (InputStream in = resource.getInputStream()) {
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                throw new IllegalStateException("Empty required classpath prompt resource: " + location);
            }
            return content;
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read classpath prompt resource: " + location, ex);
        }
    }

    private static String loadOptionalFile(String pathValue) {
        if (pathValue == null || pathValue.isBlank()) {
            return "";
        }
        Path path = Path.of(pathValue.trim());
        if (!Files.exists(path) || !Files.isRegularFile(path)) {
            log.info("Optional owner profile file not found at {}; starting with empty Block 1 owner profile", path);
            return "";
        }
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read owner profile file: " + path, ex);
        }
    }

    public record ResolvedOwnerProfile(String content, String source) {

        public ResolvedOwnerProfile {
            content = content == null ? "" : content.trim();
            if (source == null || source.isBlank()) {
                source = content.isEmpty() ? SOURCE_EMPTY : SOURCE_FILE;
            } else {
                source = source.strip();
            }
        }
    }
}
