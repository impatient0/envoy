package com.impatient0.envoy.llm;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenRouter request-level {@code provider} routing block for pinning or ordering upstream hosts
 * (e.g., pinning {@code wafer} / {@code relace} for {@code moonshotai/kimi-k3.1-pro}).
 */
public record OpenRouterProviderRouting(
        List<String> order,
        List<String> only,
        List<String> ignore,
        Boolean allowFallbacks,
        String sort,
        String dataCollection,
        Boolean zdr) {

    public OpenRouterProviderRouting {
        order = order == null ? List.of() : List.copyOf(order);
        only = only == null ? List.of() : List.copyOf(only);
        ignore = ignore == null ? List.of() : List.copyOf(ignore);
    }

    public boolean isEmpty() {
        return order.isEmpty()
                && only.isEmpty()
                && ignore.isEmpty()
                && allowFallbacks == null
                && (sort == null || sort.isBlank())
                && (dataCollection == null || dataCollection.isBlank())
                && zdr == null;
    }

    public Map<String, Object> toWireMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        if (!order.isEmpty()) {
            map.put("order", order);
        }
        if (!only.isEmpty()) {
            map.put("only", only);
        }
        if (!ignore.isEmpty()) {
            map.put("ignore", ignore);
        }
        if (allowFallbacks != null) {
            map.put("allow_fallbacks", allowFallbacks);
        }
        if (sort != null && !sort.isBlank()) {
            map.put("sort", sort.trim());
        }
        if (dataCollection != null && !dataCollection.isBlank()) {
            map.put("data_collection", dataCollection.trim());
        }
        if (zdr != null) {
            map.put("zdr", zdr);
        }
        return map;
    }
}
