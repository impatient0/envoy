package com.impatient0.envoy.runner;

/**
 * Zero-dependency script-aware token estimator for cold-start Block 3 trimming and
 * heuristic session tracking prior to Turn-1 provider usage latching (ADR 0003 §1).
 */
public final class TokenEstimator {

    private TokenEstimator() {}

    /**
     * Estimates tokens using script-aware rates:
     * ASCII letters/digits/spaces ~0.25 tok/char, Cyrillic and punctuation/newlines ~0.50 tok/char,
     * and CJK/Hangul/emoji/other non-Latin codepoints ~1.0 tok/codepoint.
     */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        long quarterTokens = 0L;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp <= 0x7F) {
                if ((cp >= 'a' && cp <= 'z')
                        || (cp >= 'A' && cp <= 'Z')
                        || (cp >= '0' && cp <= '9')
                        || cp == ' ') {
                    quarterTokens += 1L;
                } else {
                    quarterTokens += 2L;
                }
            } else if ((cp >= 0x0400 && cp <= 0x052F)
                    || (cp >= 0x0080 && cp <= 0x024F)
                    || (cp >= 0x2000 && cp <= 0x206F)) {
                quarterTokens += 2L;
            } else {
                quarterTokens += 4L;
            }
        }
        long tokens = (quarterTokens + 3L) / 4L;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, tokens));
    }
}
