package com.impatient0.envoy.honcho;

import com.impatient0.envoy.policy.ResolvedPolicy;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Enforces the Honcho cross-client and private-Hermes Scope firewall (ADR 0003 §4).
 * Resolves mutually exclusive {@code session_id} vs. {@code scope} arguments so recall never runs unscoped
 * across the shared workspace and never touches private owner-to-Hermes sessions.
 */
public final class HonchoScopeFirewall {

    private final HonchoPeerIdResolver peerIdResolver;

    public HonchoScopeFirewall(HonchoPeerIdResolver peerIdResolver) {
        this.peerIdResolver = Objects.requireNonNull(peerIdResolver, "peerIdResolver must not be null");
    }

    public ScopeTarget resolve(long chatId, ResolvedPolicy policy) {
        Objects.requireNonNull(policy, "policy must not be null");
        String chatSessionId = peerIdResolver.sessionId(chatId);
        List<String> allowed = policy.allowedHonchoScopes();
        if (allowed == null || allowed.isEmpty()) {
            return new ScopeTarget(chatSessionId, null);
        }

        Set<String> deduplicated = new LinkedHashSet<>();
        deduplicated.add(chatSessionId);
        for (String scope : allowed) {
            if (scope != null && !scope.isBlank()) {
                deduplicated.add(scope.trim());
            }
        }
        if (deduplicated.size() == 1) {
            return new ScopeTarget(chatSessionId, null);
        }
        return new ScopeTarget(null, List.copyOf(deduplicated));
    }

    public record ScopeTarget(String sessionId, List<String> scopes) {
        public ScopeTarget {
            if ((sessionId == null && scopes == null) || (sessionId != null && scopes != null)) {
                throw new IllegalArgumentException("Exactly one of sessionId or scopes must be set");
            }
            if (scopes != null) {
                scopes = List.copyOf(scopes);
            }
        }
    }
}
