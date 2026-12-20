package com.impatient0.envoy.honcho;

import java.util.List;
import java.util.Map;

/**
 * Typed Honcho {@code v3.6.2} REST API client.
 */
public interface HonchoClient {

    HonchoApiModels.Workspace getOrCreateWorkspace(String workspaceId, Map<String, Object> metadata);

    void deleteWorkspace(String workspaceId);

    HonchoApiModels.Peer getOrCreatePeer(String workspaceId, String peerId, Map<String, Object> metadata);

    HonchoApiModels.Session getOrCreateSession(
            String workspaceId, String sessionId, Map<String, HonchoApiModels.PeerConfig> peers, List<String> scopes);

    default void deleteSession(String workspaceId, String sessionId) {
        throw new UnsupportedOperationException("deleteSession not implemented");
    }

    HonchoApiModels.Session addSessionPeers(
            String workspaceId, String sessionId, Map<String, HonchoApiModels.PeerConfig> peers);

    void updateSessionPeerConfig(
            String workspaceId, String sessionId, String peerId, HonchoApiModels.PeerConfig config);

    HonchoApiModels.Scope getOrCreateScope(String workspaceId, String scopeId);

    void addScopeSessions(String workspaceId, String scopeId, List<String> sessionIds);

    List<HonchoApiModels.Message> addMessages(
            String workspaceId, String sessionId, List<HonchoApiModels.MessageInput> messages);

    HonchoApiModels.PeerCardResponse getPeerCard(String workspaceId, String peerId, String targetPeerId);

    HonchoApiModels.PeerContextResponse getPeerContext(String workspaceId, String peerId);

    HonchoApiModels.RepresentationResponse getPeerRepresentation(
            String workspaceId, String peerId, HonchoApiModels.RepresentationRequest request);

    HonchoApiModels.ChatResponse chatWithPeer(
            String workspaceId, String peerId, HonchoApiModels.ChatRequest request);
}
