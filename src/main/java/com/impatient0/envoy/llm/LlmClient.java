package com.impatient0.envoy.llm;

/**
 * Thin protocol wire client executing explicit {@link LlmRequest} payloads (ADR 0002 §2).
 */
public interface LlmClient {

    LlmResponse complete(LlmRequest request, ResolvedLlmRoute route) throws InterruptedException;
}
