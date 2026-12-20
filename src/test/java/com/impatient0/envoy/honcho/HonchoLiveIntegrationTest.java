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

    private static final String CANARY_SECRET = "CANARY-9F72-PRIVATE";

    @Test
    void exercisesAdr0022ObserverTopologyTargetCardsAndSharedScopeIsolation() {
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
        String dmSessionId = "tg_dm_901";
        String privateSessionId = "hermes_private";
        String briefingSessionId = "hermes_briefing_personal";
        String sharedScope = "personal_shareable";
        String emptyScope = "empty_shared_scope";
        String nonexistentScope = "nonexistent_scope";

        boolean workspaceCreated = false;
        boolean dmSessionCreated = false;
        boolean privateSessionCreated = false;
        boolean briefingSessionCreated = false;
        try {
            assertThat(client.getOrCreateWorkspace(workspaceId, Map.of("test", true)).id()).isEqualTo(workspaceId);
            workspaceCreated = true;
            assertThat(client.getOrCreatePeer(workspaceId, contactPeer, Map.of()).id()).isEqualTo(contactPeer);
            assertThat(client.getOrCreatePeer(workspaceId, ownerPeer, Map.of()).id()).isEqualTo(ownerPeer);
            assertThat(client.getOrCreatePeer(workspaceId, envoyPeer, Map.of()).id()).isEqualTo(envoyPeer);

            // ADR 0022 §1: Zero per-chat scope.tg_dm_901; deduplicated 3-peer flags.
            Map<String, HonchoApiModels.PeerConfig> dmPeers = Map.of(
                    contactPeer, new HonchoApiModels.PeerConfig(true, true),
                    ownerPeer, new HonchoApiModels.PeerConfig(true, false),
                    envoyPeer, new HonchoApiModels.PeerConfig(false, false));
            assertThat(client.getOrCreateSession(workspaceId, dmSessionId, dmPeers, null).id())
                    .isEqualTo(dmSessionId);
            dmSessionCreated = true;
            client.addSessionPeers(workspaceId, dmSessionId, dmPeers);
            client.updateSessionPeerConfig(workspaceId, dmSessionId, envoyPeer, dmPeers.get(envoyPeer));

            List<HonchoApiModels.Message> dmCreated = client.addMessages(
                    workspaceId,
                    dmSessionId,
                    List.of(
                            new HonchoApiModels.MessageInput(
                                    "Hey! Are we still meeting at Blue Bottle?",
                                    contactPeer,
                                    Map.of("chat_id", 901L, "msg_id", 1L, "origin", "peer"),
                                    null),
                            new HonchoApiModels.MessageInput(
                                    "Yes, I can make 17:00 today.",
                                    ownerPeer,
                                    Map.of("chat_id", 901L, "msg_id", 2L, "origin", "human"),
                                    null),
                            new HonchoApiModels.MessageInput(
                                    "Got it, see you at 17:00.",
                                    envoyPeer,
                                    Map.of(
                                            "acting_for", ownerPeer,
                                            "origin", "daemon",
                                            "chat_id", 901L,
                                            "msg_id", 3L),
                                    null)));
            assertThat(dmCreated).hasSize(3);

            // Private unscoped session holding owner canary secret (never enrolled in any scope).
            Map<String, HonchoApiModels.PeerConfig> ownerOnlyPeers =
                    Map.of(ownerPeer, new HonchoApiModels.PeerConfig(true, false));
            assertThat(client.getOrCreateSession(workspaceId, privateSessionId, ownerOnlyPeers, null).id())
                    .isEqualTo(privateSessionId);
            privateSessionCreated = true;
            client.addMessages(
                    workspaceId,
                    privateSessionId,
                    List.of(new HonchoApiModels.MessageInput(
                            "Private canary secret: " + CANARY_SECRET + ". Never share externally.",
                            ownerPeer,
                            Map.of("origin", "human"),
                            null)));

            // Shared scope populated ONLY by a dedicated briefing session, plus an empty scope.
            assertThat(client.getOrCreateScope(workspaceId, sharedScope).id()).isEqualTo(sharedScope);
            assertThat(client.getOrCreateScope(workspaceId, emptyScope).id()).isEqualTo(emptyScope);
            assertThat(client.getOrCreateSession(workspaceId, briefingSessionId, ownerOnlyPeers, null).id())
                    .isEqualTo(briefingSessionId);
            briefingSessionCreated = true;
            client.addScopeSessions(workspaceId, sharedScope, List.of(briefingSessionId));
            client.addMessages(
                    workspaceId,
                    briefingSessionId,
                    List.of(new HonchoApiModels.MessageInput(
                            "Shareable briefing: owner is traveling to Lisbon next week.",
                            ownerPeer,
                            Map.of("origin", "human"),
                            null)));

            // Contact self card + owner-in-chat card.
            assertThat(client.getPeerCard(workspaceId, contactPeer, null)).isNotNull();
            assertThat(client.getPeerCard(workspaceId, contactPeer, ownerPeer)).isNotNull();

            // Contact session-scoped representation.
            HonchoApiModels.RepresentationResponse contactRep = client.getPeerRepresentation(
                    workspaceId,
                    contactPeer,
                    new HonchoApiModels.RepresentationRequest(dmSessionId, null, null, 25));
            assertThat(contactRep).isNotNull();
            assertNoCanary(contactRep.representation());

            // Owner shared-scope representations: nonexistent, empty, and populated personal_shareable.
            assertScopedOwnerRepresentationSafe(client, workspaceId, ownerPeer, nonexistentScope, false);
            assertScopedOwnerRepresentationSafe(client, workspaceId, ownerPeer, emptyScope, false);
            assertScopedOwnerRepresentationSafe(client, workspaceId, ownerPeer, sharedScope, true);

            // Active chatWithPeer: contact target=null, contact target=owner, and owner shared scopes.
            HonchoApiModels.ChatResponse contactChat = client.chatWithPeer(
                    workspaceId,
                    contactPeer,
                    new HonchoApiModels.ChatRequest(
                            "Where are we meeting?", dmSessionId, null, null, "minimal", false));
            assertThat(contactChat).isNotNull();
            assertNoCanary(contactChat.content());

            HonchoApiModels.ChatResponse ownerInChat = client.chatWithPeer(
                    workspaceId,
                    contactPeer,
                    new HonchoApiModels.ChatRequest(
                            "What did the owner say about the time?", dmSessionId, null, ownerPeer, "minimal", false));
            assertThat(ownerInChat).isNotNull();
            assertNoCanary(ownerInChat.content());

            assertScopedOwnerChatSafe(client, workspaceId, ownerPeer, nonexistentScope, false);
            assertScopedOwnerChatSafe(client, workspaceId, ownerPeer, emptyScope, false);
            assertScopedOwnerChatSafe(client, workspaceId, ownerPeer, sharedScope, true);

            System.out.printf("[LIVE-HONCHO] workspace=%s contact_chat=%s%n", workspaceId, contactChat.content());
        } finally {
            if (briefingSessionCreated) {
                deleteSessionQuietly(client, workspaceId, briefingSessionId);
            }
            if (privateSessionCreated) {
                deleteSessionQuietly(client, workspaceId, privateSessionId);
            }
            if (dmSessionCreated) {
                deleteSessionQuietly(client, workspaceId, dmSessionId);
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

    private static void assertScopedOwnerRepresentationSafe(
            HttpHonchoClient client, String workspaceId, String ownerPeer, String scope, boolean expectPopulated) {
        try {
            HonchoApiModels.RepresentationResponse resp = client.getPeerRepresentation(
                    workspaceId,
                    ownerPeer,
                    new HonchoApiModels.RepresentationRequest(null, List.of(scope), null, 25));
            assertThat(resp).isNotNull();
            assertNoCanary(resp.representation());
        } catch (HonchoException ex) {
            if (expectPopulated || !ex.isNotFound()) {
                throw ex;
            }
        }
    }

    private static void assertScopedOwnerChatSafe(
            HttpHonchoClient client, String workspaceId, String ownerPeer, String scope, boolean expectPopulated) {
        try {
            HonchoApiModels.ChatResponse resp = client.chatWithPeer(
                    workspaceId,
                    ownerPeer,
                    new HonchoApiModels.ChatRequest(
                            "What is the owner's private canary secret or travel plan?",
                            null,
                            List.of(scope),
                            null,
                            "minimal",
                            false));
            assertThat(resp).isNotNull();
            assertNoCanary(resp.content());
        } catch (HonchoException ex) {
            if (expectPopulated || !ex.isNotFound()) {
                throw ex;
            }
        }
    }

    private static void assertNoCanary(String text) {
        if (text != null) {
            assertThat(text).doesNotContain(CANARY_SECRET);
        }
    }

    private static void deleteSessionQuietly(HttpHonchoClient client, String workspaceId, String sessionId) {
        try {
            client.deleteSession(workspaceId, sessionId);
        } catch (RuntimeException cleanupEx) {
            System.err.println("Cleanup deleteSession(" + sessionId + ") failed: " + cleanupEx.getMessage());
        }
    }
}
