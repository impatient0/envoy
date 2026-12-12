package com.impatient0.envoy.mcp;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpTransportSessionClosedException;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared programmatic Streamable HTTP MCP transport builder and tool invocation helper (ADR 0002 §2).
 */
public final class McpTransportSupport {

    private static final Logger log = LoggerFactory.getLogger(McpTransportSupport.class);

    private static final McpSchema.Implementation CLIENT_INFO =
            McpSchema.Implementation.builder("envoy", "0.1.0").build();

    private McpTransportSupport() {}

    record EndpointParts(String baseUri, String endpoint) {}

    static EndpointParts splitEndpointUrl(String fullUrl) {
        if (fullUrl == null || fullUrl.isBlank()) {
            throw new IllegalArgumentException("MCP URL must not be blank");
        }
        URI uri = URI.create(fullUrl.strip());
        if (uri.getScheme() == null || uri.getRawAuthority() == null) {
            throw new IllegalArgumentException("MCP URL must be an absolute HTTP(S) URI: " + fullUrl);
        }
        String baseUri = uri.getScheme() + "://" + uri.getRawAuthority();
        String rawPath = uri.getRawPath();
        String rawQuery = uri.getRawQuery();
        String endpoint = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
        if (rawQuery != null && !rawQuery.isEmpty()) {
            endpoint = endpoint + "?" + rawQuery;
        }
        return new EndpointParts(baseUri, endpoint);
    }

    public static String joinEndpointUrl(String baseUrl, String path) {
        Objects.requireNonNull(baseUrl, "baseUrl must not be null");
        Objects.requireNonNull(path, "path must not be null");
        String trimmedBase = baseUrl.strip();
        while (trimmedBase.endsWith("/")) {
            trimmedBase = trimmedBase.substring(0, trimmedBase.length() - 1);
        }
        String normalizedPath = path.startsWith("/") ? path : "/" + path;
        return trimmedBase + normalizedPath;
    }

    static McpSyncClient openClient(
            String fullUrl,
            String bearerToken,
            JsonMapper jsonMapper,
            Duration connectTimeout,
            Duration requestTimeout) {
        if (bearerToken == null || bearerToken.isBlank()) {
            throw new IllegalArgumentException("Bearer token must not be blank");
        }
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");

        EndpointParts parts = splitEndpointUrl(fullUrl);
        String token = bearerToken.strip();
        HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport.builder(parts.baseUri())
                .endpoint(parts.endpoint())
                .openConnectionOnStartup(false)
                .jsonMapper(new JacksonMcpJsonMapper(jsonMapper))
                .connectTimeout(connectTimeout)
                .addHttpRequestCustomizer((requestBuilder, method, uri, body, context) ->
                        requestBuilder.setHeader("Authorization", "Bearer " + token))
                .build();

        McpSyncClient client = McpClient.sync(transport)
                .clientInfo(CLIENT_INFO)
                .initializationTimeout(connectTimeout)
                .requestTimeout(requestTimeout)
                .build();
        try {
            client.initialize();
            return client;
        } catch (RuntimeException ex) {
            try {
                client.close();
            } catch (RuntimeException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    static JsonMapper lenientReaderMapper(JsonMapper baseMapper) {
        return baseMapper.rebuild()
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .build();
    }

    static <T> T callTool(
            McpSyncClient client,
            JsonMapper jsonMapper,
            String toolName,
            Map<String, Object> arguments,
            Class<T> responseType) {
        JsonMapper readerMapper = lenientReaderMapper(jsonMapper);
        McpSchema.CallToolResult result = invokeTool(client, toolName, arguments);

        if (result.structuredContent() != null) {
            try {
                return readerMapper.convertValue(result.structuredContent(), responseType);
            } catch (JacksonException ex) {
                throw new TgCadenceToolException(
                        toolName, "Failed to decode structuredContent for " + toolName, ex);
            }
        }

        String jsonText = extractTextContent(result);
        if (jsonText.isBlank()) {
            throw new TgCadenceToolException(
                    toolName, WritePolicyReason.UNKNOWN, null, "Empty tool response", "");
        }
        try {
            return readerMapper.readValue(jsonText, responseType);
        } catch (JacksonException ex) {
            throw new TgCadenceToolException(
                    toolName, "Failed to decode JSON tool response for " + toolName, ex);
        }
    }

    static <T> Optional<T> callOptionalTool(
            McpSyncClient client,
            JsonMapper jsonMapper,
            String toolName,
            Map<String, Object> arguments,
            Class<T> responseType) {
        JsonMapper readerMapper = lenientReaderMapper(jsonMapper);
        McpSchema.CallToolResult result = invokeTool(client, toolName, arguments);

        if (result.structuredContent() != null) {
            try {
                if (result.structuredContent() instanceof Map<?, ?> map
                        && map.size() == 1
                        && map.containsKey("result")) {
                    Object inner = map.get("result");
                    if (inner == null) {
                        return Optional.empty();
                    }
                    return Optional.of(readerMapper.convertValue(inner, responseType));
                }
                return Optional.of(readerMapper.convertValue(result.structuredContent(), responseType));
            } catch (JacksonException ex) {
                throw new TgCadenceToolException(
                        toolName, "Failed to decode structuredContent for " + toolName, ex);
            }
        }

        String jsonText = extractTextContent(result);
        if (jsonText.isBlank() || "null".equalsIgnoreCase(jsonText.strip())) {
            return Optional.empty();
        }
        try {
            JsonNode tree = readerMapper.readTree(jsonText);
            if (tree == null || tree.isNull()) {
                return Optional.empty();
            }
            if (tree.isObject() && tree.size() == 1 && tree.has("result")) {
                JsonNode inner = tree.get("result");
                if (inner == null || inner.isNull()) {
                    return Optional.empty();
                }
                return Optional.of(readerMapper.treeToValue(inner, responseType));
            }
            return Optional.of(readerMapper.treeToValue(tree, responseType));
        } catch (JacksonException ex) {
            throw new TgCadenceToolException(
                    toolName, "Failed to decode JSON tool response for " + toolName, ex);
        }
    }

    private static McpSchema.CallToolResult invokeTool(
            McpSyncClient client, String toolName, Map<String, Object> arguments) {
        McpSchema.CallToolResult result;
        try {
            result = client.callTool(McpSchema.CallToolRequest.builder(toolName)
                    .arguments(arguments)
                    .build());
        } catch (McpError err) {
            String message = err.getJsonRpcError() != null && err.getJsonRpcError().message() != null
                    ? err.getJsonRpcError().message()
                    : err.getMessage();
            WritePolicyErrorParser.ParsedToolError parsed = WritePolicyErrorParser.parse(message);
            if (parsed.reason() != WritePolicyReason.UNKNOWN) {
                throw TgCadenceToolException.fromToolErrorText(toolName, message);
            }
            // Preserve protocol/transport McpError cause so stale-session detection never triggers on isError=true tool results.
            throw new TgCadenceToolException(toolName, message, err);
        } catch (RuntimeException ex) {
            throw new TgCadenceToolException(toolName, ex.getMessage(), ex);
        }

        if (Boolean.TRUE.equals(result.isError())) {
            String errorText = extractTextContent(result);
            throw TgCadenceToolException.fromToolErrorText(toolName, errorText);
        }
        return result;
    }

    static boolean isStaleSessionError(TgCadenceToolException ex) {
        if (ex == null || ex.reason() != WritePolicyReason.UNKNOWN || ex.rawReasonCode() != null) {
            return false;
        }
        Throwable cause = ex.getCause();
        if (cause == null) {
            return false;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> queue = new ArrayDeque<>();
        queue.add(cause);
        while (!queue.isEmpty()) {
            Throwable current = queue.removeFirst();
            if (!visited.add(current)) {
                continue;
            }
            if (current instanceof McpTransportSessionNotFoundException
                    || current instanceof McpTransportSessionClosedException) {
                return true;
            }
            if (isStaleSessionMessage(current.getMessage())) {
                return true;
            }
            if (current.getCause() != null) {
                queue.addLast(current.getCause());
            }
            for (Throwable suppressed : current.getSuppressed()) {
                queue.addLast(suppressed);
            }
        }
        return false;
    }

    private static boolean isStaleSessionMessage(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("mcp session with server terminated")
                || lower.contains("transport has already been closed")
                || (lower.contains("mcp session")
                        && (lower.contains("terminated") || lower.contains("has been closed")))
                || lower.contains("session not found")
                || (lower.contains("session") && lower.contains("not found on the server"))
                || lower.contains("no valid session")
                || lower.contains("invalid session id");
    }

    /**
     * Thread-safe lazy MCP client holder that resets and retries once on stale Streamable HTTP session termination
     * for static idempotent clients (ADR 0002 §2).
     */
    static final class ManagedMcpSession implements AutoCloseable {

        private final String clientName;
        private final Supplier<McpSyncClient> clientOpener;
        private final Object lock = new Object();
        private volatile McpSyncClient client;
        private volatile boolean closed;

        ManagedMcpSession(String clientName, Supplier<McpSyncClient> clientOpener) {
            this.clientName = Objects.requireNonNull(clientName, "clientName must not be null");
            this.clientOpener = Objects.requireNonNull(clientOpener, "clientOpener must not be null");
        }

        <T> T executeWithStaleSessionRetry(String toolName, Function<McpSyncClient, T> action) {
            McpSyncClient current = ensureClient();
            try {
                return action.apply(current);
            } catch (TgCadenceToolException ex) {
                if (closed || !isStaleSessionError(ex)) {
                    throw ex;
                }
                McpSyncClient refreshed = resetAndReopenClient(current, toolName, ex);
                try {
                    return action.apply(refreshed);
                } catch (TgCadenceToolException retryEx) {
                    if (retryEx != ex) {
                        retryEx.addSuppressed(ex);
                    }
                    throw retryEx;
                }
            }
        }

        private McpSyncClient ensureClient() {
            if (closed) {
                throw new IllegalStateException(clientName + " is closed");
            }
            McpSyncClient existing = this.client;
            if (existing != null) {
                return existing;
            }
            synchronized (lock) {
                return ensureClientLocked();
            }
        }

        private McpSyncClient ensureClientLocked() {
            if (closed) {
                throw new IllegalStateException(clientName + " is closed");
            }
            if (this.client == null) {
                this.client = Objects.requireNonNull(clientOpener.get(), "openClient must not return null");
            }
            return this.client;
        }

        private McpSyncClient resetAndReopenClient(
                McpSyncClient failedClient, String toolName, TgCadenceToolException initialFailure) {
            synchronized (lock) {
                if (closed) {
                    throw new IllegalStateException(clientName + " is closed");
                }
                if (this.client == failedClient) {
                    log.warn(
                            "Resetting stale {} MCP session after '{}' failure: {}",
                            clientName,
                            toolName,
                            initialFailure.getMessage());
                    this.client = null;
                    closeQuietly(failedClient);
                }
                try {
                    return ensureClientLocked();
                } catch (TgCadenceToolException ex) {
                    ex.addSuppressed(initialFailure);
                    throw ex;
                } catch (RuntimeException ex) {
                    if (closed) {
                        throw new IllegalStateException(clientName + " is closed", ex);
                    }
                    TgCadenceToolException wrapped =
                            new TgCadenceToolException(toolName, ex.getMessage(), ex);
                    wrapped.addSuppressed(initialFailure);
                    throw wrapped;
                }
            }
        }

        @Override
        public void close() {
            synchronized (lock) {
                closed = true;
                McpSyncClient current = this.client;
                this.client = null;
                closeQuietly(current);
            }
        }

        private static void closeQuietly(McpSyncClient client) {
            if (client == null) {
                return;
            }
            try {
                client.close();
            } catch (RuntimeException ex) {
                log.debug("Ignoring exception while closing stale MCP client", ex);
            }
        }
    }

    private static String extractTextContent(McpSchema.CallToolResult result) {
        if (result.content() == null || result.content().isEmpty()) {
            return "";
        }
        return result.content().stream()
                .filter(McpSchema.TextContent.class::isInstance)
                .map(McpSchema.TextContent.class::cast)
                .map(McpSchema.TextContent::text)
                .filter(Objects::nonNull)
                .collect(Collectors.joining("\n"));
    }
}
