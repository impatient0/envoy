package com.impatient0.envoy.honcho;

import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.ContactMemoryProvider;
import com.impatient0.envoy.runner.ContactMemorySnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Honcho {@code v3.6.2} implementation of {@link ContactMemoryProvider} enforcing
 * tag-gated {@code honchoSync} and Scope firewall isolation (ADR 0003 §3–4).
 */
public final class HonchoContactMemoryProvider implements ContactMemoryProvider {

    private static final Logger log = LoggerFactory.getLogger(HonchoContactMemoryProvider.class);

    private final HonchoClient honchoClient;
    private final HonchoProperties properties;
    private final HonchoPeerIdResolver peerIdResolver;
    private final HonchoScopeFirewall scopeFirewall;

    public HonchoContactMemoryProvider(
            HonchoClient honchoClient,
            HonchoProperties properties,
            HonchoPeerIdResolver peerIdResolver,
            HonchoScopeFirewall scopeFirewall) {
        this.honchoClient = Objects.requireNonNull(honchoClient, "honchoClient must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.peerIdResolver = Objects.requireNonNull(peerIdResolver, "peerIdResolver must not be null");
        this.scopeFirewall = Objects.requireNonNull(scopeFirewall, "scopeFirewall must not be null");
    }

    @Override
    public boolean isAvailable() {
        return properties.getBaseUrl() != null
                && !properties.getBaseUrl().isBlank()
                && properties.getWorkspaceId() != null
                && !properties.getWorkspaceId().isBlank();
    }

    @Override
    public Optional<ContactMemorySnapshot> loadOnWake(long chatId, String externalPeerId, ResolvedPolicy policy) {
        if (policy == null || !policy.honchoSync()) {
            return Optional.empty();
        }
        try {
            String workspaceId = peerIdResolver.validateId(properties.getWorkspaceId(), "workspaceId");
            String contactPeerId = peerIdResolver.resolveContactPeerId(chatId, externalPeerId);
            HonchoScopeFirewall.ScopeTarget target = scopeFirewall.resolve(chatId, policy);

            String peerCard = fetchPeerCard(workspaceId, contactPeerId, chatId);
            String representation = fetchRepresentation(workspaceId, contactPeerId, target, chatId);

            ContactMemorySnapshot snapshot = new ContactMemorySnapshot(peerCard, representation);
            return snapshot.isEmpty() ? Optional.empty() : Optional.of(snapshot);
        } catch (RuntimeException ex) {
            log.warn("Failed open loading Honcho wake snapshot for chat_id={}: {}", chatId, ex.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public String recallMemory(long chatId, String externalPeerId, ResolvedPolicy policy, String question) {
        if (policy == null || !policy.honchoSync()) {
            return "Long-term memory recall is disabled for this contact policy.";
        }
        if (question == null || question.isBlank()) {
            return "Question must not be blank for memory recall.";
        }

        String workspaceId = peerIdResolver.validateId(properties.getWorkspaceId(), "workspaceId");
        String contactPeerId = peerIdResolver.resolveContactPeerId(chatId, externalPeerId);
        HonchoScopeFirewall.ScopeTarget target = scopeFirewall.resolve(chatId, policy);

        try {
            HonchoApiModels.ChatRequest request = new HonchoApiModels.ChatRequest(
                    question.strip(),
                    target.sessionId(),
                    target.scopes(),
                    null,
                    properties.getChatReasoningLevel(),
                    false);
            HonchoApiModels.ChatResponse response = honchoClient.chatWithPeer(workspaceId, contactPeerId, request);
            if (response == null || response.content() == null || response.content().isBlank()) {
                return "No relevant long-term memory found.";
            }
            return response.content().strip();
        } catch (HonchoException ex) {
            if (ex.isNotFound()) {
                log.debug("Honcho recall found no peer/session for chat_id={} peer_id={}", chatId, contactPeerId);
                return "No long-term memory is indexed for this contact yet.";
            }
            log.warn("Honcho recall_memory failed for chat_id={}: {}", chatId, ex.getMessage());
            return "Long-term memory recall is temporarily unavailable.";
        }
    }

    private String fetchPeerCard(String workspaceId, String contactPeerId, long chatId) {
        try {
            HonchoApiModels.PeerCardResponse response = honchoClient.getPeerCard(workspaceId, contactPeerId, null);
            if (response == null || response.peerCard().isEmpty()) {
                return null;
            }
            List<String> lines = new ArrayList<>();
            for (String item : response.peerCard()) {
                if (item != null && !item.isBlank()) {
                    lines.add("- " + item.strip());
                }
            }
            return lines.isEmpty() ? null : String.join("\n", lines);
        } catch (HonchoException ex) {
            if (ex.isNotFound()) {
                log.debug("Honcho peer card not found yet for chat_id={} peer_id={}", chatId, contactPeerId);
            } else {
                log.warn("Honcho peer card lookup failed for chat_id={}: {}", chatId, ex.getMessage());
            }
            return null;
        }
    }

    private String fetchRepresentation(
            String workspaceId, String contactPeerId, HonchoScopeFirewall.ScopeTarget target, long chatId) {
        try {
            HonchoApiModels.RepresentationRequest request = new HonchoApiModels.RepresentationRequest(
                    target.sessionId(),
                    target.scopes(),
                    null,
                    properties.getMaxConclusions());
            HonchoApiModels.RepresentationResponse response =
                    honchoClient.getPeerRepresentation(workspaceId, contactPeerId, request);
            if (response == null || response.representation() == null || response.representation().isBlank()) {
                return null;
            }
            return response.representation().strip();
        } catch (HonchoException ex) {
            if (ex.isNotFound()) {
                log.debug("Honcho representation not found yet for chat_id={} peer_id={}", chatId, contactPeerId);
            } else {
                log.warn("Honcho representation lookup failed for chat_id={}: {}", chatId, ex.getMessage());
            }
            return null;
        }
    }
}
