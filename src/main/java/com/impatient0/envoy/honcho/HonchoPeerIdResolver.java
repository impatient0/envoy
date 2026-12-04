package com.impatient0.envoy.honcho;

import java.util.regex.Pattern;

/**
 * Zero-admin Honcho identifier resolver enforcing {@code ^[a-zA-Z0-9_-]+$} (max 512 chars; ADR 0003 §4).
 */
public final class HonchoPeerIdResolver {

    static final int MAX_ID_LENGTH = 512;
    private static final Pattern VALID_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]+$");
    private static final Pattern HAS_ALPHANUMERIC = Pattern.compile(".*[a-zA-Z0-9].*");
    private static final Pattern DISALLOWED_CHARS = Pattern.compile("[^a-zA-Z0-9_-]+");

    /**
     * Resolves {@code sanitize(external_peer_id) ?? ("tg_" + chatId)} without requiring {@code /mcp} admin writes.
     */
    public String resolveContactPeerId(long chatId, String externalPeerId) {
        if (externalPeerId != null && !externalPeerId.isBlank()) {
            String sanitized = DISALLOWED_CHARS.matcher(externalPeerId.trim()).replaceAll("_");
            if (sanitized.length() > MAX_ID_LENGTH) {
                sanitized = sanitized.substring(0, MAX_ID_LENGTH);
            }
            if (!sanitized.isEmpty()
                    && VALID_ID_PATTERN.matcher(sanitized).matches()
                    && HAS_ALPHANUMERIC.matcher(sanitized).matches()) {
                return sanitized;
            }
        }
        return "tg_" + chatId;
    }

    public String sessionId(long chatId) {
        return "tg_dm_" + chatId;
    }

    public String chatScopeId(long chatId) {
        return sessionId(chatId);
    }

    public String validateId(String candidate, String label) {
        if (candidate == null || candidate.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        String trimmed = candidate.trim();
        if (trimmed.length() > MAX_ID_LENGTH || !VALID_ID_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    label + " must match ^[a-zA-Z0-9_-]+$ and length <= " + MAX_ID_LENGTH + ": " + trimmed);
        }
        return trimmed;
    }
}
