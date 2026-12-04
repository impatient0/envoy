package com.impatient0.envoy.mcp;

import io.modelcontextprotocol.client.McpSyncClient;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

/**
 * Programmatic factory opening isolated {@link DialogMcpClient} instances per single-chat Bearer token (ADR 0002 §2).
 */
public class DialogMcpClientFactory {

    private final TgCadenceMcpProperties properties;
    private final JsonMapper jsonMapper;

    public DialogMcpClientFactory(TgCadenceMcpProperties properties, JsonMapper jsonMapper) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public DialogMcpClient open(String dialogMcpUrl, String dialogMcpToken) {
        McpSyncClient client = McpTransportSupport.openClient(
                dialogMcpUrl,
                dialogMcpToken,
                jsonMapper,
                properties.connectTimeout(),
                properties.requestTimeout());
        return new DialogMcpClient(client, jsonMapper);
    }

    public DialogMcpClient open(MintedDialogTokenResponse mintedToken) {
        Objects.requireNonNull(mintedToken, "mintedToken must not be null");
        return open(mintedToken.dialogMcpUrl(), mintedToken.dialogMcpToken());
    }
}
