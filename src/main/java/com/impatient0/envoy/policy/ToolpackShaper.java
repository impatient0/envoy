package com.impatient0.envoy.policy;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Capability-aligned LLM toolpack shaper enforcing ADR 0003 §1 (alphabetical stability),
 * ADR 0004 §1, §5 (safety), and ADR 0006 §1 (3-tier mode tool gating without legacy allow_write).
 */
public final class ToolpackShaper {

    /**
     * Runner-internal {@code tg-cadence} tools that must never be exposed in any LLM schema
     * (ADR 0004 §1, §4; Cadence Protocol v1.2 §4.3; ADR 0005 §1; ADR 0006 §1).
     * {@code cancel_outbound_jobs} stays runner-internal behind {@code escalate_to_owner} so Soft-Stall can drain
     * {@code send_message} before pausing autonomy and always pair pauses with owner notification;
     * {@code leave_chat} stays runner-internal so only the runtime trims active viewport holds.
     */
    public static final Set<String> FORBIDDEN_LLM_TOOLS =
            Set.of("get_job_status", "get_message_media", "leave_chat", "cancel_outbound_jobs");

    public static final String SEND_STICKER_TOOL = "send_sticker";

    /**
     * Outbound {@code /mcp/dialog} write tools omitted whenever {@code mode != autonomous}.
     */
    public static final Set<String> DIALOG_WRITE_TOOLS = Set.of(
            "send_message",
            "send_reaction",
            SEND_STICKER_TOOL,
            "edit_message",
            "delete_message",
            "mark_as_read");

    public static final String SHADOW_DRAFT_TOOL = "save_shadow_draft";
    public static final String HONCHO_RECALL_TOOL = "recall_memory";
    public static final String LIST_JAILED_DOCS_TOOL = "list_jailed_docs";
    public static final String READ_JAILED_DOC_TOOL = "read_jailed_doc";
    public static final String WEB_SEARCH_TOOL = "web_search";
    public static final String RECORD_DIRECTIVE_OUTCOME_TOOL = "record_directive_outcome";
    public static final String NOOP_TOOL = "noop";
    public static final String ESCALATE_TOOL = "escalate_to_owner";

    private final PolicyCatalogProvider catalogProvider;

    public ToolpackShaper(PolicyCatalogProvider catalogProvider) {
        this.catalogProvider = Objects.requireNonNull(catalogProvider, "catalogProvider must not be null");
    }

    public static ToolpackShaper forStaticCatalog(PolicyCatalog catalog) {
        return new ToolpackShaper(
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")));
    }

    /**
     * Shapes the alphabetically sorted list of tool names exposed to the LLM for the resolved policy.
     */
    public List<String> shapeTools(ResolvedPolicy policy) {
        return shapeTools(policy, true, true, false);
    }

    /**
     * Shapes the alphabetically sorted list of tool names exposed to the LLM for the resolved policy
     * and runtime availability of optional jailed-doc and web-search tools (ADR 0003 §1, ADR 0004 §1).
     */
    public List<String> shapeTools(
            ResolvedPolicy policy,
            boolean jailedDocsAvailable,
            boolean webSearchAvailable) {
        return shapeTools(policy, jailedDocsAvailable, webSearchAvailable, false);
    }

    /**
     * Shapes the alphabetically sorted list of tool names exposed to the LLM including conditional
     * {@code record_directive_outcome} exposure when active standing directives exist (ADR 0004 §5).
     */
    public List<String> shapeTools(
            ResolvedPolicy policy,
            boolean jailedDocsAvailable,
            boolean webSearchAvailable,
            boolean hasActiveDirectives) {
        return shapeTools(policy, jailedDocsAvailable, webSearchAvailable, hasActiveDirectives, true);
    }

    /**
     * Shapes the alphabetically sorted list of tool names exposed to the LLM strictly from {@code policy.mode()},
     * including conditional {@code record_directive_outcome} exposure and memory-backend availability gating
     * (ADR 0003 §1, §4; ADR 0004 §1, §5; ADR 0006 §1).
     */
    public List<String> shapeTools(
            ResolvedPolicy policy,
            boolean jailedDocsAvailable,
            boolean webSearchAvailable,
            boolean hasActiveDirectives,
            boolean memoryAvailable) {
        return shapeTools(
                policy,
                jailedDocsAvailable,
                webSearchAvailable,
                hasActiveDirectives,
                memoryAvailable,
                false);
    }

    /**
     * Shapes the alphabetically sorted list of tool names exposed to the LLM strictly from {@code policy.mode()},
     * gating {@code record_directive_outcome}, {@code recall_memory}, and {@code send_sticker} on runtime
     * backend and per-chat grounded catalog availability (ADR 0003 §1, §4; ADR 0004 §1, §5; ADR 0006 §1; ADR 0013 §3).
     */
    public List<String> shapeTools(
            ResolvedPolicy policy,
            boolean jailedDocsAvailable,
            boolean webSearchAvailable,
            boolean hasActiveDirectives,
            boolean memoryAvailable,
            boolean hasGroundedStickerCatalog) {
        return shapeToolsInternal(
                policy,
                jailedDocsAvailable,
                webSearchAvailable,
                hasActiveDirectives,
                memoryAvailable,
                hasGroundedStickerCatalog,
                false);
    }

    /**
     * Shapes the alphabetically sorted read-only escalation toolpack for base {@code observe_only}
     * post-mission {@code TAIL_WATCH}: read-only tools permitted by policy plus {@code escalate_to_owner}
     * and {@code noop}, strictly stripping all {@link #DIALOG_WRITE_TOOLS}, {@code save_shadow_draft},
     * and {@code record_directive_outcome} (ADR 0022 §4).
     */
    public List<String> shapeTailWatchTools(
            ResolvedPolicy policy,
            boolean jailedDocsAvailable,
            boolean webSearchAvailable,
            boolean memoryAvailable) {
        Objects.requireNonNull(policy, "policy must not be null");
        if (policy.mode() != PolicyMode.OBSERVE_ONLY) {
            throw new IllegalArgumentException(
                    "shapeTailWatchTools requires OBSERVE_ONLY policy mode, got " + policy.mode());
        }
        return shapeToolsInternal(
                policy,
                jailedDocsAvailable,
                webSearchAvailable,
                false,
                memoryAvailable,
                false,
                true);
    }

    private List<String> shapeToolsInternal(
            ResolvedPolicy policy,
            boolean jailedDocsAvailable,
            boolean webSearchAvailable,
            boolean hasActiveDirectives,
            boolean memoryAvailable,
            boolean hasGroundedStickerCatalog,
            boolean tailWatch) {
        Objects.requireNonNull(policy, "policy must not be null");
        if (policy.mode() == PolicyMode.IGNORE || policy.toolpack() == null) {
            return List.of();
        }

        List<String> configuredTools = catalogProvider.current().toolpacks()
                .getOrDefault(policy.toolpack(), List.of());
        Set<String> shaped = new LinkedHashSet<>(configuredTools);

        // Hard invariant (ADR 0004 §1): runner-only tools are never exposed even if misconfigured in YAML.
        shaped.removeAll(FORBIDDEN_LLM_TOOLS);

        // ADR 0003 §4, ADR 0004 §1: gate Honcho recall on policy honcho_sync and configured memory backend so Block 1 never advertises dead tools.
        if (!policy.honchoSync() || !memoryAvailable) {
            shaped.remove(HONCHO_RECALL_TOOL);
        }

        // ADR 0004 §1: strip unconfigured/disabled optional tools so Block 1 never advertises dead tools.
        if (!jailedDocsAvailable) {
            shaped.remove(LIST_JAILED_DOCS_TOOL);
            shaped.remove(READ_JAILED_DOC_TOOL);
        }
        if (!webSearchAvailable) {
            shaped.remove(WEB_SEARCH_TOOL);
        }

        // ADR 0013 §3: dynamically gate send_sticker on a grounded per-chat sticker library so Block 1 never advertises ungrounded sticker writes.
        if (!hasGroundedStickerCatalog) {
            shaped.remove(SEND_STICKER_TOOL);
        }

        switch (policy.mode()) {
            case OBSERVE_ONLY -> {
                shaped.removeAll(DIALOG_WRITE_TOOLS);
                shaped.remove(SHADOW_DRAFT_TOOL);
                shaped.remove(RECORD_DIRECTIVE_OUTCOME_TOOL);
                if (tailWatch) {
                    // ADR 0022 §4: Escalation-only tail watch exposes only read-only tools plus escalate_to_owner and noop.
                    shaped.add(NOOP_TOOL);
                    shaped.add(ESCALATE_TOOL);
                } else {
                    shaped.remove(NOOP_TOOL);
                    shaped.remove(ESCALATE_TOOL);
                }
            }
            case SHADOW_DRAFT -> {
                shaped.removeAll(DIALOG_WRITE_TOOLS);
                shaped.add(SHADOW_DRAFT_TOOL);
                shaped.add(NOOP_TOOL);
                shaped.add(ESCALATE_TOOL);
                if (hasActiveDirectives) {
                    shaped.add(RECORD_DIRECTIVE_OUTCOME_TOOL);
                } else {
                    shaped.remove(RECORD_DIRECTIVE_OUTCOME_TOOL);
                }
            }
            case AUTONOMOUS -> {
                shaped.remove(SHADOW_DRAFT_TOOL);
                shaped.add(NOOP_TOOL);
                shaped.add(ESCALATE_TOOL);
                if (hasActiveDirectives) {
                    shaped.add(RECORD_DIRECTIVE_OUTCOME_TOOL);
                } else {
                    shaped.remove(RECORD_DIRECTIVE_OUTCOME_TOOL);
                }
            }
            case IGNORE -> {
                return List.of();
            }
        }

        // Re-assert forbidden invariant after all mutations and sort alphabetically for Block 1 prompt caching (ADR 0003 §1).
        shaped.removeAll(FORBIDDEN_LLM_TOOLS);
        return shaped.stream().sorted(String::compareTo).toList();
    }
}
