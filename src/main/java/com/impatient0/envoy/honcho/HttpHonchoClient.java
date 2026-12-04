package com.impatient0.envoy.honcho;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Explicit JDK 25 {@link HttpClient} + Jackson 3 adapter for Honcho {@code v3.6.2} REST endpoints.
 * Never logs or exposes {@code apiKey} in exceptions or {@code toString()}.
 */
public final class HttpHonchoClient implements HonchoClient {

    public static final int MAX_MESSAGES_PER_BATCH = 100;
    public static final int MAX_MESSAGE_CONTENT_CHARS = 25_000;

    private static final TypeReference<List<HonchoApiModels.Message>> MESSAGE_LIST_TYPE = new TypeReference<>() {};

    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final String baseUrl;
    private final String apiKey;
    private final Duration requestTimeout;
    private final Duration chatTimeout;

    public HttpHonchoClient(
            HttpClient httpClient,
            JsonMapper jsonMapper,
            String baseUrl,
            String apiKey,
            Duration requestTimeout) {
        this(httpClient, jsonMapper, baseUrl, apiKey, requestTimeout, requestTimeout);
    }

    public HttpHonchoClient(
            HttpClient httpClient,
            JsonMapper jsonMapper,
            String baseUrl,
            String apiKey,
            Duration requestTimeout,
            Duration chatTimeout) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.apiKey = (apiKey == null || apiKey.isBlank()) ? null : apiKey.strip();
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
        this.chatTimeout = Objects.requireNonNull(chatTimeout, "chatTimeout must not be null");
    }

    @Override
    public HonchoApiModels.Workspace getOrCreateWorkspace(String workspaceId, Map<String, Object> metadata) {
        requireNonBlank(workspaceId, "workspaceId");
        return sendJson(
                "POST",
                "/v3/workspaces",
                new HonchoApiModels.CreateWorkspaceRequest(workspaceId, metadata),
                HonchoApiModels.Workspace.class);
    }

    @Override
    public void deleteWorkspace(String workspaceId) {
        requireNonBlank(workspaceId, "workspaceId");
        sendNoContent("DELETE", "/v3/workspaces/" + encodeSegment(workspaceId), null);
    }

    @Override
    public HonchoApiModels.Peer getOrCreatePeer(String workspaceId, String peerId, Map<String, Object> metadata) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(peerId, "peerId");
        return sendJson(
                "POST",
                workspacePath(workspaceId) + "/peers",
                new HonchoApiModels.CreatePeerRequest(peerId, metadata),
                HonchoApiModels.Peer.class);
    }

    @Override
    public HonchoApiModels.Session getOrCreateSession(
            String workspaceId, String sessionId, Map<String, HonchoApiModels.PeerConfig> peers, List<String> scopes) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(sessionId, "sessionId");
        return sendJson(
                "POST",
                workspacePath(workspaceId) + "/sessions",
                new HonchoApiModels.CreateSessionRequest(sessionId, peers, scopes),
                HonchoApiModels.Session.class);
    }

    @Override
    public void deleteSession(String workspaceId, String sessionId) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(sessionId, "sessionId");
        sendNoContent("DELETE", workspacePath(workspaceId) + "/sessions/" + encodeSegment(sessionId), null);
    }

    @Override
    public HonchoApiModels.Session addSessionPeers(
            String workspaceId, String sessionId, Map<String, HonchoApiModels.PeerConfig> peers) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(sessionId, "sessionId");
        Objects.requireNonNull(peers, "peers must not be null");
        return sendJson(
                "POST",
                workspacePath(workspaceId) + "/sessions/" + encodeSegment(sessionId) + "/peers",
                peers,
                HonchoApiModels.Session.class);
    }

    @Override
    public void updateSessionPeerConfig(
            String workspaceId, String sessionId, String peerId, HonchoApiModels.PeerConfig config) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(sessionId, "sessionId");
        requireNonBlank(peerId, "peerId");
        Objects.requireNonNull(config, "config must not be null");
        sendNoContent(
                "PUT",
                workspacePath(workspaceId)
                        + "/sessions/"
                        + encodeSegment(sessionId)
                        + "/peers/"
                        + encodeSegment(peerId)
                        + "/config",
                config);
    }

    @Override
    public HonchoApiModels.Scope getOrCreateScope(String workspaceId, String scopeId) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(scopeId, "scopeId");
        return sendJson(
                "POST",
                workspacePath(workspaceId) + "/scopes",
                new HonchoApiModels.CreateScopeRequest(scopeId),
                HonchoApiModels.Scope.class);
    }

    @Override
    public void addScopeSessions(String workspaceId, String scopeId, List<String> sessionIds) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(scopeId, "scopeId");
        Objects.requireNonNull(sessionIds, "sessionIds must not be null");
        sendNoContent(
                "POST",
                workspacePath(workspaceId) + "/scopes/" + encodeSegment(scopeId) + "/sessions",
                new HonchoApiModels.AddScopeSessionsRequest(sessionIds));
    }

    @Override
    public List<HonchoApiModels.Message> addMessages(
            String workspaceId, String sessionId, List<HonchoApiModels.MessageInput> messages) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(sessionId, "sessionId");
        Objects.requireNonNull(messages, "messages must not be null");
        if (messages.isEmpty()) {
            return List.of();
        }
        if (messages.size() > MAX_MESSAGES_PER_BATCH) {
            throw new IllegalArgumentException(
                    "Honcho batch exceeds maxItems=" + MAX_MESSAGES_PER_BATCH + ": " + messages.size());
        }
        for (HonchoApiModels.MessageInput msg : messages) {
            if (msg.content() == null || msg.content().length() > MAX_MESSAGE_CONTENT_CHARS) {
                throw new IllegalArgumentException(
                        "Honcho message content must be non-null and <= " + MAX_MESSAGE_CONTENT_CHARS + " chars");
            }
        }
        String raw = execute(
                "POST",
                workspacePath(workspaceId) + "/sessions/" + encodeSegment(sessionId) + "/messages",
                new HonchoApiModels.CreateMessagesRequest(messages));
        try {
            return jsonMapper.readValue(raw, MESSAGE_LIST_TYPE);
        } catch (JacksonException ex) {
            throw new HonchoException(0, false, "Failed to parse Honcho messages response", ex);
        }
    }

    @Override
    public HonchoApiModels.PeerCardResponse getPeerCard(String workspaceId, String peerId) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(peerId, "peerId");
        return sendJson(
                "GET",
                workspacePath(workspaceId) + "/peers/" + encodeSegment(peerId) + "/card",
                null,
                HonchoApiModels.PeerCardResponse.class);
    }

    @Override
    public HonchoApiModels.PeerContextResponse getPeerContext(String workspaceId, String peerId) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(peerId, "peerId");
        return sendJson(
                "GET",
                workspacePath(workspaceId) + "/peers/" + encodeSegment(peerId) + "/context",
                null,
                HonchoApiModels.PeerContextResponse.class);
    }

    @Override
    public HonchoApiModels.RepresentationResponse getPeerRepresentation(
            String workspaceId, String peerId, HonchoApiModels.RepresentationRequest request) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(peerId, "peerId");
        Objects.requireNonNull(request, "request must not be null");
        return sendJson(
                "POST",
                workspacePath(workspaceId) + "/peers/" + encodeSegment(peerId) + "/representation",
                request,
                HonchoApiModels.RepresentationResponse.class);
    }

    @Override
    public HonchoApiModels.ChatResponse chatWithPeer(
            String workspaceId, String peerId, HonchoApiModels.ChatRequest request) {
        requireNonBlank(workspaceId, "workspaceId");
        requireNonBlank(peerId, "peerId");
        Objects.requireNonNull(request, "request must not be null");
        return sendJson(
                "POST",
                workspacePath(workspaceId) + "/peers/" + encodeSegment(peerId) + "/chat",
                request,
                HonchoApiModels.ChatResponse.class,
                chatTimeout);
    }

    private <T> T sendJson(String method, String path, Object body, Class<T> responseType) {
        return sendJson(method, path, body, responseType, requestTimeout);
    }

    private <T> T sendJson(String method, String path, Object body, Class<T> responseType, Duration timeout) {
        String raw = execute(method, path, body, timeout);
        try {
            return jsonMapper.readValue(raw, responseType);
        } catch (JacksonException ex) {
            throw new HonchoException(0, false, "Failed to parse Honcho response for " + method + " " + path, ex);
        }
    }

    private void sendNoContent(String method, String path, Object body) {
        execute(method, path, body, requestTimeout);
    }

    private String execute(String method, String path, Object body) {
        return execute(method, path, body, requestTimeout);
    }

    private String execute(String method, String path, Object body, Duration timeout) {
        URI uri = URI.create(baseUrl + path);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(timeout);
        if ("http".equalsIgnoreCase(uri.getScheme())) {
            // Avoid Java HttpClient h2c Upgrade headers over cleartext HTTP, which cause Python Uvicorn/h11 to drop POST bodies.
            builder.version(HttpClient.Version.HTTP_1_1);
        }
        if (apiKey != null) {
            builder.header("Authorization", "Bearer " + apiKey);
        }

        if (body != null) {
            String json;
            try {
                json = jsonMapper.writeValueAsString(body);
            } catch (JacksonException ex) {
                throw new HonchoException(0, false, "Failed to serialize Honcho request for " + method + " " + path, ex);
            }
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HonchoException(0, false, "Interrupted calling Honcho " + method + " " + path, ex);
        } catch (IOException ex) {
            throw new HonchoException(0, true, "Transport error calling Honcho " + method + " " + path + ": " + ex.getMessage(), ex);
        }

        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            boolean retryable = status == 429 || status >= 500;
            throw new HonchoException(
                    status,
                    retryable,
                    "Honcho " + method + " " + path + " returned HTTP " + status + ": " + truncateError(response.body()));
        }
        return response.body();
    }

    private static String workspacePath(String workspaceId) {
        return "/v3/workspaces/" + encodeSegment(workspaceId);
    }

    private static String encodeSegment(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Honcho baseUrl must not be blank");
        }
        String trimmed = raw.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static void requireNonBlank(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
    }

    private static String truncateError(String body) {
        if (body == null || body.isBlank()) {
            return "<empty>";
        }
        String compact = body.replaceAll("\\s+", " ").trim();
        return compact.length() <= 300 ? compact : compact.substring(0, 300) + "...";
    }
}
