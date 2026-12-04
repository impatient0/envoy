package com.impatient0.envoy.runner;

import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.ShadowDraft;

/**
 * SPI notified whenever a turn persists a new {@link ShadowDraft} (wired to Hermes V2 webhooks in M3.1).
 */
@FunctionalInterface
public interface ShadowDraftNotifier {

    void notifyCreated(ShadowDraft draft, ResolvedPolicy policy, String displayName);
}
