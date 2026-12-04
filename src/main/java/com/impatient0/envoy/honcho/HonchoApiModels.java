package com.impatient0.envoy.honcho;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/**
 * Typed wire DTOs matching Honcho {@code v3.6.2} OpenAPI schemas.
 */
public final class HonchoApiModels {

    private HonchoApiModels() {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CreateWorkspaceRequest(
            String id,
            Map<String, Object> metadata) {
        public CreateWorkspaceRequest {
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Workspace(
            String id,
            Map<String, Object> metadata) {
        public Workspace {
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CreatePeerRequest(
            String id,
            Map<String, Object> metadata) {
        public CreatePeerRequest {
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Peer(
            String id,
            @JsonProperty("workspace_id") String workspaceId,
            Map<String, Object> metadata) {
        public Peer {
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }
    }

    public record PeerConfig(
            @JsonProperty("observe_me") boolean observeMe,
            @JsonProperty("observe_others") boolean observeOthers) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CreateSessionRequest(
            String id,
            Map<String, PeerConfig> peers,
            List<String> scopes) {
        public CreateSessionRequest {
            peers = peers == null ? null : Map.copyOf(peers);
            scopes = scopes == null ? null : List.copyOf(scopes);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Session(
            String id,
            @JsonProperty("workspace_id") String workspaceId,
            Map<String, Object> metadata) {
        public Session {
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CreateScopeRequest(String id) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Scope(
            String id,
            @JsonProperty("workspace_id") String workspaceId) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AddScopeSessionsRequest(@JsonProperty("session_ids") List<String> sessionIds) {
        public AddScopeSessionsRequest {
            sessionIds = sessionIds == null ? List.of() : List.copyOf(sessionIds);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MessageInput(
            String content,
            @JsonProperty("peer_id") String peerId,
            Map<String, Object> metadata,
            @JsonProperty("created_at") String createdAt) {
        public MessageInput {
            metadata = metadata == null ? null : Map.copyOf(metadata);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CreateMessagesRequest(List<MessageInput> messages) {
        public CreateMessagesRequest {
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Message(
            String id,
            String content,
            @JsonProperty("peer_id") String peerId,
            @JsonProperty("session_id") String sessionId,
            Map<String, Object> metadata,
            @JsonProperty("created_at") String createdAt) {
        public Message {
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PeerCardResponse(@JsonProperty("peer_card") List<String> peerCard) {
        public PeerCardResponse {
            peerCard = peerCard == null ? List.of() : List.copyOf(peerCard);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PeerContextResponse(
            @JsonProperty("peer_id") String peerId,
            @JsonProperty("target_id") String targetId,
            String representation,
            @JsonProperty("peer_card") List<String> peerCard) {
        public PeerContextResponse {
            peerCard = peerCard == null ? List.of() : List.copyOf(peerCard);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RepresentationRequest(
            @JsonProperty("session_id") String sessionId,
            Object scope,
            String target,
            @JsonProperty("max_conclusions") Integer maxConclusions) {
        public RepresentationRequest {
            if (sessionId != null && scope != null) {
                throw new IllegalArgumentException("session_id and scope are mutually exclusive in Honcho v3");
            }
            if (scope instanceof List<?> list) {
                scope = List.copyOf(list);
            }
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RepresentationResponse(String representation) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ChatRequest(
            String query,
            @JsonProperty("session_id") String sessionId,
            Object scope,
            String target,
            @JsonProperty("reasoning_level") String reasoningLevel,
            Boolean stream) {
        public ChatRequest {
            if (sessionId != null && scope != null) {
                throw new IllegalArgumentException("session_id and scope are mutually exclusive in Honcho v3");
            }
            if (scope instanceof List<?> list) {
                scope = List.copyOf(list);
            }
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChatResponse(String content) {}
}
