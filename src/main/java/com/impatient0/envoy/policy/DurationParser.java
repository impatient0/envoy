package com.impatient0.envoy.policy;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses compact YAML durations (e.g. {@code 30s}, {@code 5m}, {@code 1h}) and ISO-8601 durations strictly.
 */
public final class DurationParser {

    private static final Pattern COMPACT_PATTERN = Pattern.compile("^(\\d+)(ms|s|m|h|d|w)$");

    private DurationParser() {}

    public static Duration parseNonNegative(String raw, String fieldName) {
        Duration duration = parse(raw, fieldName);
        if (duration.isNegative()) {
            throw new PolicyValidationException(fieldName + " must not be negative: '" + raw + "'");
        }
        return duration;
    }

    public static Duration parsePositive(String raw, String fieldName) {
        Duration duration = parseNonNegative(raw, fieldName);
        if (duration.isZero()) {
            throw new PolicyValidationException(fieldName + " must be positive: '" + raw + "'");
        }
        return duration;
    }

    private static Duration parse(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new PolicyValidationException(fieldName + " must not be blank");
        }
        String trimmed = raw.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        Matcher matcher = COMPACT_PATTERN.matcher(lower);
        if (matcher.matches()) {
            long amount;
            try {
                amount = Long.parseLong(matcher.group(1));
            } catch (NumberFormatException e) {
                throw new PolicyValidationException("Duration overflow for " + fieldName + ": '" + raw + "'", e);
            }
            return switch (matcher.group(2)) {
                case "ms" -> Duration.ofMillis(amount);
                case "s" -> Duration.ofSeconds(amount);
                case "m" -> Duration.ofMinutes(amount);
                case "h" -> Duration.ofHours(amount);
                case "d" -> Duration.ofDays(amount);
                case "w" -> Duration.ofDays(Math.multiplyExact(amount, 7L));
                default -> throw new PolicyValidationException("Unsupported unit in " + fieldName + ": '" + raw + "'");
            };
        }
        if (trimmed.startsWith("P") || trimmed.startsWith("p") || trimmed.startsWith("-P") || trimmed.startsWith("-p")) {
            try {
                return Duration.parse(trimmed.toUpperCase(Locale.ROOT));
            } catch (DateTimeParseException e) {
                throw new PolicyValidationException("Malformed ISO-8601 duration for " + fieldName + ": '" + raw + "'", e);
            }
        }
        throw new PolicyValidationException("Malformed duration for " + fieldName + ": '" + raw + "'");
    }
}
