package com.impatient0.envoy.honcho;

import com.impatient0.envoy.policy.ResolvedPolicy;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Enforces the Honcho cross-client and private-Hermes Scope firewall (ADR 0003 §4, ADR 0022 §1, §4).
 * Resolves chat-local {@code session_id} separately from validated owner-authorized shared scopes so recall
 * never prepends per-chat {@code tg_dm_<chat_id>} scopes and never falls back to unscoped {@code owner_peer}.
 */
public final class HonchoScopeFirewall {

    private final HonchoPeerIdResolver peerIdResolver;

    public HonchoScopeFirewall(HonchoPeerIdResolver peerIdResolver) {
        this.peerIdResolver = Objects.requireNonNull(peerIdResolver, "peerIdResolver must not be null");
    }

    public String resolveChatSessionId(long chatId) {
        return peerIdResolver.sessionId(chatId);
    }

    public List<String> resolveAllowedSharedScopes(ResolvedPolicy policy) {
        Objects.requireNonNull(policy, "policy must not be null");
        List<String> allowed = policy.allowedHonchoScopes();
        if (allowed == null || allowed.isEmpty()) {
            return List.of();
        }

        // ADR 0022 §1, §4: Keep shared scopes strictly separate from per-chat tg_dm_<chat_id> sessions.
        Set<String> deduplicated = new LinkedHashSet<>();
        for (String scope : allowed) {
            if (scope != null && !scope.isBlank()) {
                deduplicated.add(scope.trim());
            }
        }
        return deduplicated.isEmpty() ? List.of() : List.copyOf(deduplicated);
    }
}
