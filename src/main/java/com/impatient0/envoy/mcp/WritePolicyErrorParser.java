package com.impatient0.envoy.mcp;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses {@code tg-cadence} {@code ToolError} strings carrying {@code [<reason>] <detail>} prefixes,
 * including FastMCP's {@code "Error executing tool <name>: "} wrapper.
 */
public final class WritePolicyErrorParser {

    private static final Pattern PREFIX_PATTERN = Pattern.compile(
            "^(?:Error executing tool [^:]+:\\s*)?\\[([a-z0-9_]+)]\\s*(.*)$",
            Pattern.DOTALL);

    private WritePolicyErrorParser() {}

    public static ParsedToolError parse(String rawMessage) {
        if (rawMessage == null || rawMessage.isBlank()) {
            return new ParsedToolError(WritePolicyReason.UNKNOWN, null, "");
        }
        String trimmed = rawMessage.strip();
        Matcher matcher = PREFIX_PATTERN.matcher(trimmed);
        if (matcher.matches()) {
            String rawCode = matcher.group(1);
            String detail = matcher.group(2).strip();
            return new ParsedToolError(WritePolicyReason.fromCode(rawCode), rawCode, detail);
        }
        return new ParsedToolError(WritePolicyReason.UNKNOWN, null, trimmed);
    }

    public record ParsedToolError(
            WritePolicyReason reason,
            String rawReasonCode,
            String detail) {

        public boolean isSilentAbort() {
            return reason.isSilentAbort();
        }
    }
}
