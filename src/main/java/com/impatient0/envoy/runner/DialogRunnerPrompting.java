package com.impatient0.envoy.runner;

import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ToolpackShaper;
import java.util.Objects;

/**
 * Policy, toolpack, LLM routing, prompt assembly, and session-cache collaborators for
 * {@link DialogTurnRunner}.
 */
public record DialogRunnerPrompting(
        PolicyResolver policyResolver,
        PolicyOverrideService policyOverrideService,
        ToolpackShaper toolpackShaper,
        DialogToolCatalog toolCatalog,
        LlmRouter llmRouter,
        PromptAssembler promptAssembler,
        PromptResourceLoader promptResources,
        CacheSessionStore sessionStore) {

    public DialogRunnerPrompting {
        Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        Objects.requireNonNull(policyOverrideService, "policyOverrideService must not be null");
        Objects.requireNonNull(toolpackShaper, "toolpackShaper must not be null");
        Objects.requireNonNull(toolCatalog, "toolCatalog must not be null");
        Objects.requireNonNull(llmRouter, "llmRouter must not be null");
        Objects.requireNonNull(promptAssembler, "promptAssembler must not be null");
        Objects.requireNonNull(promptResources, "promptResources must not be null");
        Objects.requireNonNull(sessionStore, "sessionStore must not be null");
    }
}
