package com.impatient0.envoy.admin;

import com.impatient0.envoy.pacing.PacingWorkbenchService;
import com.impatient0.envoy.pacing.PacingWorkbenchService.AutoFitCommand;
import com.impatient0.envoy.pacing.PacingWorkbenchService.AutoFitOutcome;
import com.impatient0.envoy.pacing.PacingWorkbenchService.SimulateCommand;
import com.impatient0.envoy.pacing.PacingWorkbenchService.SimulateResult;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Authenticated Admin REST endpoints for Pacing Workbench simulation and preview-only Auto-Fit
 * under {@code /admin/api/pacing/**} (ADR 0008 §4).
 */
@RestController
@RequestMapping("/admin/api/pacing")
public class AdminPacingController {

    private static final Set<String> SIMULATE_FIELDS = Set.of(
            "scope_type",
            "scope_key",
            "lookback_days",
            "seed",
            "pool_seeds",
            "llm_latency_sec",
            "candidate_overrides",
            "include_trace",
            "trace_chat_id",
            "refresh_history");

    private static final Set<String> AUTOFIT_FIELDS = Set.of(
            "scope_type",
            "scope_key",
            "lookback_days",
            "seed",
            "pool_seeds",
            "llm_latency_sec",
            "candidate_overrides",
            "fit_focus",
            "refresh_history");

    private final PacingWorkbenchService workbenchService;

    public AdminPacingController(PacingWorkbenchService workbenchService) {
        this.workbenchService = Objects.requireNonNull(workbenchService, "workbenchService must not be null");
    }

    @PostMapping("/simulate")
    public SimulateResult simulate(@RequestBody(required = false) JsonNode body) {
        ObjectNodeCheck obj = validateBody(body, SIMULATE_FIELDS);
        ScopeType scopeType = ScopeType.fromWire(requireNonBlankString(obj.node(), "scope_type"));
        String scopeKey = requireNonBlankString(obj.node(), "scope_key");
        Integer lookbackDays = parseLookbackDays(obj.node());
        Long seed = parseOptionalLong(obj.node(), "seed");
        Integer poolSeeds = parseOptionalInt(obj.node(), "pool_seeds");
        Double llmLatencySec = parseOptionalDouble(obj.node(), "llm_latency_sec");
        Map<String, JsonNode> candidateOverrides = parseCandidateOverrides(obj.node());
        boolean includeTrace = parseOptionalBoolean(obj.node(), "include_trace", false);
        Long traceChatId = parseOptionalLong(obj.node(), "trace_chat_id");
        boolean refreshHistory = parseOptionalBoolean(obj.node(), "refresh_history", false);

        return workbenchService.simulate(new SimulateCommand(
                scopeType,
                scopeKey,
                lookbackDays,
                seed,
                poolSeeds,
                llmLatencySec,
                candidateOverrides,
                includeTrace,
                traceChatId,
                refreshHistory));
    }

    @PostMapping("/autofit")
    public AutoFitOutcome autoFit(@RequestBody(required = false) JsonNode body) {
        ObjectNodeCheck obj = validateBody(body, AUTOFIT_FIELDS);
        ScopeType scopeType = ScopeType.fromWire(requireNonBlankString(obj.node(), "scope_type"));
        String scopeKey = requireNonBlankString(obj.node(), "scope_key");
        Integer lookbackDays = parseLookbackDays(obj.node());
        Long seed = parseOptionalLong(obj.node(), "seed");
        Integer poolSeeds = parseOptionalInt(obj.node(), "pool_seeds");
        Double llmLatencySec = parseOptionalDouble(obj.node(), "llm_latency_sec");
        Map<String, JsonNode> candidateOverrides = parseCandidateOverrides(obj.node());
        Boolean fitFocus = parseOptionalBooleanObject(obj.node(), "fit_focus");
        boolean refreshHistory = parseOptionalBoolean(obj.node(), "refresh_history", false);

        return workbenchService.autoFit(new AutoFitCommand(
                scopeType,
                scopeKey,
                lookbackDays,
                seed,
                poolSeeds,
                llmLatencySec,
                candidateOverrides,
                fitFocus,
                refreshHistory));
    }

    private static ObjectNodeCheck validateBody(JsonNode body, Set<String> allowedFields) {
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object");
        }
        for (String key : body.propertyNames()) {
            if (!allowedFields.contains(key)) {
                throw new IllegalArgumentException("Unexpected request property '" + key + "'");
            }
        }
        return new ObjectNodeCheck(body);
    }

    private static String requireNonBlankString(JsonNode body, String field) {
        JsonNode val = body.get(field);
        if (val == null || !val.isString() || val.asString().isBlank()) {
            throw new IllegalArgumentException(field + " must be a non-blank string");
        }
        return val.asString().strip();
    }

    private static Integer parseLookbackDays(JsonNode body) {
        if (!body.has("lookback_days")) {
            return PacingWorkbenchService.DEFAULT_LOOKBACK_DAYS;
        }
        JsonNode val = body.get("lookback_days");
        if (val == null || val.isNull()) {
            return null;
        }
        if (!val.isIntegralNumber()) {
            throw new IllegalArgumentException("lookback_days must be an integer or null");
        }
        int days = val.asInt();
        if (days < 0) {
            throw new IllegalArgumentException("lookback_days must be >= 0");
        }
        return days == 0 ? null : days;
    }

    private static Long parseOptionalLong(JsonNode body, String field) {
        if (!body.has(field)) {
            return null;
        }
        JsonNode val = body.get(field);
        if (val == null || val.isNull()) {
            return null;
        }
        if (!val.isIntegralNumber()) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        return val.asLong();
    }

    private static Integer parseOptionalInt(JsonNode body, String field) {
        if (!body.has(field)) {
            return null;
        }
        JsonNode val = body.get(field);
        if (val == null || val.isNull()) {
            return null;
        }
        if (!val.isIntegralNumber()) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        return val.asInt();
    }

    private static Double parseOptionalDouble(JsonNode body, String field) {
        if (!body.has(field)) {
            return null;
        }
        JsonNode val = body.get(field);
        if (val == null || val.isNull()) {
            return null;
        }
        if (!val.isNumber()) {
            throw new IllegalArgumentException(field + " must be a number");
        }
        return val.asDouble();
    }

    private static boolean parseOptionalBoolean(JsonNode body, String field, boolean defaultVal) {
        Boolean parsed = parseOptionalBooleanObject(body, field);
        return parsed != null ? parsed : defaultVal;
    }

    private static Boolean parseOptionalBooleanObject(JsonNode body, String field) {
        if (!body.has(field)) {
            return null;
        }
        JsonNode val = body.get(field);
        if (val == null || val.isNull()) {
            return null;
        }
        if (!val.isBoolean()) {
            throw new IllegalArgumentException(field + " must be a boolean");
        }
        return val.asBoolean();
    }

    private static Map<String, JsonNode> parseCandidateOverrides(JsonNode body) {
        if (!body.has("candidate_overrides")) {
            return Map.of();
        }
        JsonNode node = body.get("candidate_overrides");
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("candidate_overrides must be a JSON object");
        }
        Map<String, JsonNode> overrides = new LinkedHashMap<>();
        for (var entry : node.properties()) {
            overrides.put(entry.getKey(), entry.getValue());
        }
        return overrides;
    }

    private record ObjectNodeCheck(JsonNode node) {}
}
