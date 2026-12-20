package com.impatient0.envoy.honcho;

import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.ContactMemoryProvider;
import com.impatient0.envoy.runner.ContactMemorySnapshot;
import com.impatient0.envoy.runner.MemoryRecallSubject;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Honcho {@code v3.6.2} implementation of {@link ContactMemoryProvider} enforcing observer-scoped
 * wake snapshots, {@code subject}-routed recall, self-alias isolation, and Scope firewall isolation
 * (ADR 0003 §3–4, ADR 0022 §2, §4).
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
        if (policy == null
                || !policy.honchoSync()
                || policy.mode() == PolicyMode.IGNORE
                || policy.mode() == PolicyMode.OBSERVE_ONLY) {
            return Optional.empty();
        }
        try {
            String workspaceId = peerIdResolver.validateId(properties.getWorkspaceId(), "workspaceId");
            String ownerPeerId = peerIdResolver.validateId(properties.getOwnerPeerId(), "ownerPeerId");
            String contactPeerId = peerIdResolver.validateId(
                    peerIdResolver.resolveContactPeerId(chatId, externalPeerId), "contactPeerId");
            // ADR 0022 §2: Fail closed so Envoy never reads (owner_peer -> owner_peer) on self-alias.
            if (contactPeerId.equals(ownerPeerId)) {
                log.warn(
                        "Skipping Honcho wake snapshot for chat_id={}: contactPeerId ({}) aliases ownerPeerId",
                        chatId,
                        contactPeerId);
                return Optional.empty();
            }
            String chatSessionId = scopeFirewall.resolveChatSessionId(chatId);
            List<String> allowedSharedScopes = scopeFirewall.resolveAllowedSharedScopes(policy);

            String peerCard = fetchPeerCard(workspaceId, contactPeerId, null, chatId, "contact peer card");
            String representation = fetchRepresentation(
                    workspaceId,
                    contactPeerId,
                    new HonchoApiModels.RepresentationRequest(
                            chatSessionId, null, null, properties.getMaxConclusions()),
                    chatId,
                    "contact representation");
            // ADR 0022 §4: Load owner-in-chat card only (no second /representation call on wake).
            String ownerCardInChat = fetchPeerCard(
                    workspaceId, contactPeerId, ownerPeerId, chatId, "owner-in-chat peer card");
            // ADR 0022 §4: Query shared-scope owner representation only when allowedSharedScopes is non-empty.
            String sharedOwnerRepresentation = allowedSharedScopes.isEmpty()
                    ? null
                    : fetchRepresentation(
                            workspaceId,
                            ownerPeerId,
                            new HonchoApiModels.RepresentationRequest(
                                    null, allowedSharedScopes, null, properties.getMaxConclusions()),
                            chatId,
                            "shared owner representation");

            ContactMemorySnapshot snapshot = new ContactMemorySnapshot(
                    peerCard, representation, ownerCardInChat, sharedOwnerRepresentation);
            return snapshot.isEmpty() ? Optional.empty() : Optional.of(snapshot);
        } catch (RuntimeException ex) {
            log.warn("Failed open loading Honcho wake snapshot for chat_id={}: {}", chatId, ex.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public String recallMemory(
            long chatId,
            String externalPeerId,
            ResolvedPolicy policy,
            String question,
            MemoryRecallSubject subject) {
        if (policy == null || !policy.honchoSync()) {
            return "Long-term memory recall is disabled for this contact policy.";
        }
        if (question == null || question.isBlank()) {
            return "Question must not be blank for memory recall.";
        }

        String workspaceId = peerIdResolver.validateId(properties.getWorkspaceId(), "workspaceId");
        String ownerPeerId = peerIdResolver.validateId(properties.getOwnerPeerId(), "ownerPeerId");
        String contactPeerId = peerIdResolver.validateId(
                peerIdResolver.resolveContactPeerId(chatId, externalPeerId), "contactPeerId");
        // ADR 0022 §2: Fail closed with zero HTTP calls when contact_peer aliases owner_peer.
        if (contactPeerId.equals(ownerPeerId)) {
            log.warn(
                    "Refusing Honcho recall_memory for chat_id={}: contactPeerId ({}) aliases ownerPeerId",
                    chatId,
                    contactPeerId);
            return "Long-term memory recall is disabled because this contact aliases the owner peer.";
        }

        MemoryRecallSubject effectiveSubject = subject == null ? MemoryRecallSubject.CONTACT : subject;
        String query = question.strip();
        RecallTarget target = switch (effectiveSubject) {
            case CONTACT -> new RecallTarget(
                    contactPeerId,
                    new HonchoApiModels.ChatRequest(
                            query,
                            scopeFirewall.resolveChatSessionId(chatId),
                            null,
                            null,
                            properties.getChatReasoningLevel(),
                            false));
            case OWNER -> new RecallTarget(
                    contactPeerId,
                    new HonchoApiModels.ChatRequest(
                            query,
                            scopeFirewall.resolveChatSessionId(chatId),
                            null,
                            ownerPeerId,
                            properties.getChatReasoningLevel(),
                            false));
            case SHARED -> {
                List<String> allowedSharedScopes = scopeFirewall.resolveAllowedSharedScopes(policy);
                yield allowedSharedScopes.isEmpty()
                        ? null
                        : new RecallTarget(
                                ownerPeerId,
                                new HonchoApiModels.ChatRequest(
                                        query,
                                        null,
                                        allowedSharedScopes,
                                        null,
                                        properties.getChatReasoningLevel(),
                                        false));
            }
        };
        if (target == null) {
            return "Shared owner memory scopes are not permitted for this contact policy.";
        }

        try {
            HonchoApiModels.ChatResponse response =
                    honchoClient.chatWithPeer(workspaceId, target.observerPeerId(), target.request());
            if (response == null || response.content() == null || response.content().isBlank()) {
                return "No relevant long-term memory found.";
            }
            return response.content().strip();
        } catch (HonchoException ex) {
            if (ex.isNotFound()) {
                log.debug(
                        "Honcho recall found no memory for chat_id={} subject={} observer_peer_id={}",
                        chatId,
                        effectiveSubject,
                        target.observerPeerId());
                return effectiveSubject == MemoryRecallSubject.SHARED
                        ? "No shared owner memory is available in the permitted scopes yet."
                        : "No long-term memory is indexed for this contact yet.";
            }
            log.warn(
                    "Honcho recall_memory failed for chat_id={} subject={}: {}",
                    chatId,
                    effectiveSubject,
                    ex.getMessage());
            return "Long-term memory recall is temporarily unavailable.";
        }
    }

    private record RecallTarget(String observerPeerId, HonchoApiModels.ChatRequest request) {}

    private String fetchPeerCard(
            String workspaceId, String observerPeerId, String targetPeerId, long chatId, String label) {
        try {
            HonchoApiModels.PeerCardResponse response =
                    honchoClient.getPeerCard(workspaceId, observerPeerId, targetPeerId);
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
                log.debug("Honcho {} not found yet for chat_id={} observer_peer_id={}", label, chatId, observerPeerId);
            } else {
                log.warn("Honcho {} lookup failed for chat_id={}: {}", label, chatId, ex.getMessage());
            }
            return null;
        }
    }

    private String fetchRepresentation(
            String workspaceId,
            String observerPeerId,
            HonchoApiModels.RepresentationRequest request,
            long chatId,
            String label) {
        try {
            HonchoApiModels.RepresentationResponse response =
                    honchoClient.getPeerRepresentation(workspaceId, observerPeerId, request);
            if (response == null || response.representation() == null || response.representation().isBlank()) {
                return null;
            }
            return response.representation().strip();
        } catch (HonchoException ex) {
            if (ex.isNotFound()) {
                log.debug("Honcho {} not found yet for chat_id={} observer_peer_id={}", label, chatId, observerPeerId);
            } else {
                log.warn("Honcho {} lookup failed for chat_id={}: {}", label, chatId, ex.getMessage());
            }
            return null;
        }
    }
}
