package com.impatient0.envoy.mcp;

/**
 * Exception raised when a {@code tg-cadence} MCP tool returns {@code isError=true} or fails transport execution.
 */
public class TgCadenceToolException extends RuntimeException {

    private final String toolName;
    private final WritePolicyReason reason;
    private final String rawReasonCode;
    private final String detail;

    public TgCadenceToolException(
            String toolName,
            WritePolicyReason reason,
            String rawReasonCode,
            String detail,
            String rawMessage) {
        super(formatMessage(toolName, reason, detail, rawMessage));
        this.toolName = toolName;
        this.reason = reason == null ? WritePolicyReason.UNKNOWN : reason;
        this.rawReasonCode = rawReasonCode;
        this.detail = detail == null ? "" : detail;
    }

    public TgCadenceToolException(String toolName, String rawMessage, Throwable cause) {
        super(formatMessage(toolName, WritePolicyReason.UNKNOWN, rawMessage, rawMessage), cause);
        this.toolName = toolName;
        WritePolicyErrorParser.ParsedToolError parsed = WritePolicyErrorParser.parse(rawMessage);
        this.reason = parsed.reason();
        this.rawReasonCode = parsed.rawReasonCode();
        this.detail = parsed.detail();
    }

    public static TgCadenceToolException fromToolErrorText(String toolName, String rawErrorText) {
        WritePolicyErrorParser.ParsedToolError parsed = WritePolicyErrorParser.parse(rawErrorText);
        return new TgCadenceToolException(
                toolName, parsed.reason(), parsed.rawReasonCode(), parsed.detail(), rawErrorText);
    }

    public String toolName() {
        return toolName;
    }

    public WritePolicyReason reason() {
        return reason;
    }

    public String rawReasonCode() {
        return rawReasonCode;
    }

    public String detail() {
        return detail;
    }

    public boolean isSilentAbort() {
        return reason.isSilentAbort();
    }

    private static String formatMessage(
            String toolName,
            WritePolicyReason reason,
            String detail,
            String rawMessage) {
        if (reason != null && reason != WritePolicyReason.UNKNOWN) {
            return "Tool '" + toolName + "' failed [" + reason.code() + "]: " + detail;
        }
        return "Tool '" + toolName + "' failed: " + (rawMessage == null ? "" : rawMessage);
    }
}
