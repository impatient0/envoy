package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Minted single-dialog capability token bundle returned by {@code mint_dialog_token}.
 * Redacts {@code dialogMcpToken} in {@link #toString()}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MintedDialogTokenResponse(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("mode") String mode,
        @JsonProperty("exp") long exp,
        @JsonProperty("dialog_mcp_url") String dialogMcpUrl,
        @JsonProperty("dialog_mcp_token") String dialogMcpToken) {

    @Override
    public String toString() {
        return "MintedDialogTokenResponse["
                + "chatId=" + chatId
                + ", mode=" + mode
                + ", exp=" + exp
                + ", dialogMcpUrl=" + dialogMcpUrl
                + ", dialogMcpToken=[REDACTED]"
                + "]";
    }
}
