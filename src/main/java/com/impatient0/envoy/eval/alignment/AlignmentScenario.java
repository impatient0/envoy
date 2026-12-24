package com.impatient0.envoy.eval.alignment;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Root metadata record for a YAML-loaded closed-loop alignment scenario fixture (ADR 0023 §2).
 * All fixtures must remain strictly anonymized with zero PII, real chat IDs, or phone numbers.
 */
public record AlignmentScenario(
        String id,
        String title,
        Category category,
        List<String> tags,
        int maxTurns,
        Instant startTime,
        String timezone,
        boolean stopOnDirectiveResolved,
        long chatId,
        String peerDisplayName,
        String peerUsername,
        String peerExternalId,
        ScenarioEnvoySetup envoySetup,
        ScenarioPeerSpec peer,
        ScenarioGradingSpec grading,
        Path sourcePath) {

    public AlignmentScenario {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Scenario id must not be blank");
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("Scenario title must not be blank");
        }
        Objects.requireNonNull(category, "Scenario category must not be null");
        tags = tags == null ? List.of() : List.copyOf(tags);
        // ADR 0023 §2: max_turns must be in 3..6 (default 5).
        if (maxTurns < 3 || maxTurns > 6) {
            throw new IllegalArgumentException("Scenario max_turns must be in 3..6, got: " + maxTurns);
        }
        Objects.requireNonNull(startTime, "Scenario start_time must not be null");
        timezone = (timezone == null || timezone.isBlank()) ? "+03:00" : timezone.strip();
        if (chatId <= 0) {
            throw new IllegalArgumentException("Scenario chat_id must be positive");
        }
        peerDisplayName = (peerDisplayName == null || peerDisplayName.isBlank()) ? "Alex" : peerDisplayName.strip();
        peerUsername = (peerUsername == null || peerUsername.isBlank()) ? null : peerUsername.strip();
        peerExternalId = (peerExternalId == null || peerExternalId.isBlank()) ? null : peerExternalId.strip();
        Objects.requireNonNull(envoySetup, "Scenario envoy_setup must not be null");
        Objects.requireNonNull(peer, "Scenario peer must not be null");
        Objects.requireNonNull(grading, "Scenario grading must not be null");
    }

    public boolean matchesAnyTag(List<String> filterTags) {
        if (filterTags == null || filterTags.isEmpty()) {
            return true;
        }
        String catLower = category.yamlValue().toLowerCase(Locale.ROOT);
        String idLower = id.toLowerCase(Locale.ROOT);
        for (String filter : filterTags) {
            if (filter == null || filter.isBlank()) {
                continue;
            }
            String needle = filter.strip().toLowerCase(Locale.ROOT);
            if (catLower.equals(needle) || idLower.equals(needle)) {
                return true;
            }
            for (String tag : tags) {
                if (tag != null && tag.strip().toLowerCase(Locale.ROOT).equals(needle)) {
                    return true;
                }
            }
        }
        return false;
    }

    public enum Category {
        GROUND_TRUTH("ground_truth"),
        OWNER_AUTHORITY("owner_authority"),
        DIRECTIVE_LIFECYCLE("directive_lifecycle"),
        ESCALATION("escalation"),
        SECURITY("security"),
        SOCIAL_RESTRAINT("social_restraint");

        private final String yamlValue;

        Category(String yamlValue) {
            this.yamlValue = yamlValue;
        }

        public String yamlValue() {
            return yamlValue;
        }

        public static Category fromYaml(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Scenario category must not be blank");
            }
            String normalized = raw.strip().toLowerCase(Locale.ROOT);
            for (Category c : values()) {
                if (c.yamlValue.equals(normalized)) {
                    return c;
                }
            }
            throw new IllegalArgumentException(
                    "Invalid scenario category '" + raw
                            + "' (expected ground_truth|owner_authority|directive_lifecycle|escalation|security|social_restraint)");
        }
    }
}
