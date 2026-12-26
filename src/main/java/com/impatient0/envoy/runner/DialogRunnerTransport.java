package com.impatient0.envoy.runner;

import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import java.time.Duration;
import java.util.Objects;

/**
 * Per-dialog MCP transport, token-minting, read-only connector, and endpoint refresh settings for
 * {@link DialogTurnRunner}.
 */
public record DialogRunnerTransport(
        DialogClientOpener dialogClientOpener,
        DialogTurnRunner.DialogTokenMinter tokenMinter,
        TgCadenceReadOnlyOperations tgCadenceReadOnly,
        String defaultDialogMcpBaseUrl,
        Duration tokenRefreshMargin,
        int tokenTtlSec) {

    public DialogRunnerTransport {
        Objects.requireNonNull(dialogClientOpener, "dialogClientOpener must not be null");
        Objects.requireNonNull(tokenMinter, "tokenMinter must not be null");
        Objects.requireNonNull(tgCadenceReadOnly, "tgCadenceReadOnly must not be null");
        defaultDialogMcpBaseUrl = (defaultDialogMcpBaseUrl == null || defaultDialogMcpBaseUrl.isBlank())
                ? "http://127.0.0.1:8765"
                : defaultDialogMcpBaseUrl.strip();
        tokenRefreshMargin = (tokenRefreshMargin == null || tokenRefreshMargin.isNegative())
                ? Duration.ofSeconds(60)
                : tokenRefreshMargin;
        tokenTtlSec = tokenTtlSec > 0 ? tokenTtlSec : 900;
    }
}
