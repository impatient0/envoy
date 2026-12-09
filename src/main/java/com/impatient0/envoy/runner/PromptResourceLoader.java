package com.impatient0.envoy.runner;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;

/**
 * Loads baked-in runtime mechanics ({@code prompts/dm-runtime-rules.md}) and the optional user-editable
 * {@code config/owner-profile.md} file for Block 1 prompt assembly (ADR 0003 §1).
 */
public final class PromptResourceLoader {

    private static final Logger log = LoggerFactory.getLogger(PromptResourceLoader.class);
    private static final String RUNTIME_RULES_CLASSPATH = "prompts/dm-runtime-rules.md";

    private final String runtimeRules;
    private final String ownerProfile;

    public PromptResourceLoader(String runtimeRules, String ownerProfile) {
        this.runtimeRules = Objects.requireNonNull(runtimeRules, "runtimeRules must not be null").trim();
        this.ownerProfile = ownerProfile == null ? "" : ownerProfile.trim();
    }

    public static PromptResourceLoader loadFromConfig(String ownerProfilePath) {
        String rules = loadClasspathResource(RUNTIME_RULES_CLASSPATH);
        String profile = loadOptionalFile(ownerProfilePath);
        return new PromptResourceLoader(rules, profile);
    }

    public String runtimeRules() {
        return runtimeRules;
    }

    public String ownerProfile() {
        return ownerProfile;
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
}
