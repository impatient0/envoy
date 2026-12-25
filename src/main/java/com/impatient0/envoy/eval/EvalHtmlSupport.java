package com.impatient0.envoy.eval;

import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared HTML/JSON script-escaping and single-pass placeholder substitution helpers for offline
 * evaluation HTML renderers ({@link ReplayDiffHtmlRenderer} and
 * {@link com.impatient0.envoy.eval.alignment.AlignmentHtmlRenderer}).
 */
public final class EvalHtmlSupport {

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{\\{([A-Z0-9_]+)\\}\\}");

    private EvalHtmlSupport() {}

    public static String escapeHtml(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    public static String escapeJsonForScript(String json) {
        if (json == null) {
            return "null";
        }
        return json.replace("&", "\\u0026")
                .replace("<", "\\u003c")
                .replace(">", "\\u003e")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
    }

    /**
     * Substitutes {@code {{KEY}}} placeholders in a single pass so replacement values (such as
     * serialized JSON or untrusted display names containing literal placeholder tokens) are never
     * re-scanned or expanded.
     */
    public static String renderTemplate(String template, Map<String, String> placeholders) {
        Objects.requireNonNull(template, "template must not be null");
        Objects.requireNonNull(placeholders, "placeholders must not be null");
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(template);
        StringBuilder out = new StringBuilder(template.length() + 128);
        while (matcher.find()) {
            String key = matcher.group(1);
            String replacement = placeholders.get(key);
            if (replacement != null) {
                matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
            }
        }
        matcher.appendTail(out);
        return out.toString();
    }
}
