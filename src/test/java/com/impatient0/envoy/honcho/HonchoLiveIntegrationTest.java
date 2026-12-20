package com.impatient0.envoy.honcho;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Opt-in live smoke test targeting a real Honcho {@code v3.6.2} server using a throwaway workspace.
 * Run with {@code ENVOY_LIVE_HONCHO_BASE_URL=http://... ./mvnw test -Dgroups=live -DexcludedGroups=none}.
 */
@Tag("live")
class HonchoLiveIntegrationTest {

    @Test
    void exercisesThrowawayWorkspaceThreePeerSessionScopesMessagesAndRecall() {
        String baseUrl = System.getenv("ENVOY_LIVE_HONCHO_BASE_URL");
        assumeTrue(baseUrl != null && !baseUrl.isBlank(), "ENVOY_LIVE_HONCHO_BASE_URL not set");
        String apiKey = System.getenv("ENVOY_LIVE_HONCHO_API_KEY");

        JsonMapper jsonMapper = JsonMapper.builder().build();
        HttpHonchoClient client = new HttpHonchoClient(
                HttpClient.newHttpClient(), jsonMapper, baseUrl, apiKey, Duration.ofSeconds(10), Duration.ofSeconds(45));

        String workspaceId = "envoy-live-test-" + UUID.randomUUID().toString().substring(0, 8);
        String contactPeer = "tg_901";
        String ownerPeer = "owner";
        String envoyPeer = "envoy_proxy";
        String sessionId = "tg_dm_901";

        boolean workspaceCreated = false;
        boolean sessionCreated = false;
        try {
            assertThat(client.getOrCreateWorkspace(workspaceId, Map.of("test", true)).id()).isEqualTo(workspaceId);
            workspaceCreated = true;
            assertThat(client.getOrCreatePeer(workspaceId, contactPeer, Map.of()).id()).isEqualTo(contactPeer);
            assertThat(client.getOrCreatePeer(workspaceId, ownerPeer, Map.of()).id()).isEqualTo(ownerPeer);
            assertThat(client.getOrCreatePeer(workspaceId, envoyPeer, Map.of()).id()).isEqualTo(envoyPeer);

            assertThat(client.getOrCreateScope(workspaceId, sessionId).id()).isEqualTo(sessionId);

            Map<String, HonchoApiModels.PeerConfig> peers = Map.of(
                    contactPeer, new HonchoApiModels.PeerConfig(true, false),
                    ownerPeer, new HonchoApiModels.PeerConfig(true, true),
                    envoyPeer, new HonchoApiModels.PeerConfig(false, true));
            assertThat(client.getOrCreateSession(workspaceId, sessionId, peers, List.of(sessionId)).id())
                    .isEqualTo(sessionId);
            sessionCreated = true;
            client.addSessionPeers(workspaceId, sessionId, peers);
            client.updateSessionPeerConfig(workspaceId, sessionId, envoyPeer, peers.get(envoyPeer));
            client.addScopeSessions(workspaceId, sessionId, List.of(sessionId));

            List<HonchoApiModels.Message> created = client.addMessages(
                    workspaceId,
                    sessionId,
                    List.of(
                            new HonchoApiModels.MessageInput("Hey! Are we still meeting at Blue Bottle?", contactPeer, Map.of("chat_id", 901L, "msg_id", 1L), null),
                            new HonchoApiModels.MessageInput("Yes, 17:00 works great.", envoyPeer, Map.of("acting_for", ownerPeer, "origin", "daemon", "chat_id", 901L, "msg_id", 2L), null)));
            assertThat(created).hasSize(2);

            assertThat(client.getPeerCard(workspaceId, contactPeer, null)).isNotNull();
            assertThat(client.getPeerContext(workspaceId, contactPeer)).isNotNull();
            assertThat(client.getPeerRepresentation(
                    workspaceId,
                    contactPeer,
                    new HonchoApiModels.RepresentationRequest(sessionId, null, null, 25))).isNotNull();
            HonchoApiModels.ChatResponse chatResp = client.chatWithPeer(
                    workspaceId,
                    contactPeer,
                    new HonchoApiModels.ChatRequest("Where are we meeting?", sessionId, null, null, "minimal", false));
            assertThat(chatResp).isNotNull();
            System.out.printf("[LIVE-HONCHO] workspace=%s chat_content=%s%n", workspaceId, chatResp.content());
        } finally {
            if (sessionCreated) {
                try {
                    client.deleteSession(workspaceId, sessionId);
                } catch (RuntimeException cleanupEx) {
                    System.err.println("Cleanup deleteSession failed: " + cleanupEx.getMessage());
                }
            }
            if (workspaceCreated) {
                try {
                    client.deleteWorkspace(workspaceId);
                } catch (RuntimeException cleanupEx) {
                    System.err.println("Cleanup deleteWorkspace failed: " + cleanupEx.getMessage());
                }
            }
        }
    }
}
