package com.impatient0.envoy.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider.QuarantineWarning;
import com.impatient0.envoy.policy.EarlyReadMode;
import com.impatient0.envoy.policy.MediaAction;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideSchema;
import com.impatient0.envoy.policy.PolicyOverrideSchema.FieldSpec;
import com.impatient0.envoy.policy.PolicyOverrideSchema.FieldType;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyOverrideService.PolicySnapshotView;
import com.impatient0.envoy.policy.PolicyOverrideService.ScopeProvenance;
import com.impatient0.envoy.policy.ReasoningEffort;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * 3-tier behavioral policy inspection, sparse override patching/resetting, hot-reload, and
 * effective YAML export REST endpoints under {@code /admin/api/policies} (ADR 0007 §5).
 */
@RestController
@RequestMapping("/admin/api/policies")
public class AdminPoliciesController {

    private static final String ADMIN_ACTOR = "admin";
    private static final MediaType APPLICATION_YAML_UTF8 =
            new MediaType("application", "yaml", StandardCharsets.UTF_8);
    private static final Map<String, List<FieldMetadata>> CANONICAL_SCHEMA = buildCanonicalSchema();

    private final PolicyOverrideService policyOverrideService;
    private final PolicyCatalogProvider policyCatalogProvider;

    public AdminPoliciesController(
            PolicyOverrideService policyOverrideService, PolicyCatalogProvider policyCatalogProvider) {
        this.policyOverrideService = Objects.requireNonNull(
                policyOverrideService, "policyOverrideService must not be null");
        this.policyCatalogProvider = Objects.requireNonNull(
                policyCatalogProvider, "policyCatalogProvider must not be null");
    }

    @GetMapping
    public PoliciesOverviewResponse getPolicies() {
        PolicySnapshotView view = policyOverrideService.inspectAll();
        return new PoliciesOverviewResponse(
                view.quarantineWarnings(),
                view.defaults(),
                view.primaryProfiles(),
                view.modifiers(),
                view.chatOverrides(),
                view.toolpacks(),
                CANONICAL_SCHEMA);
    }

    @PatchMapping("/{scopeType}/{scopeKey}")
    public ScopeProvenance patchScope(
            @PathVariable("scopeType") String scopeType,
            @PathVariable("scopeKey") String scopeKey,
            @RequestBody(required = false) JsonNode body) {
        ScopeType parsedScope = ScopeType.fromWire(scopeType);
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object");
        }

        Map<String, JsonNode> setFields = new LinkedHashMap<>();
        Set<String> clearFields = new LinkedHashSet<>();

        if (body.has("fields") || body.has("clear_fields")) {
            for (String key : body.propertyNames()) {
                if (!"fields".equals(key) && !"clear_fields".equals(key)) {
                    throw new IllegalArgumentException("Unexpected request property '" + key + "'");
                }
            }
            JsonNode fieldsNode = body.get("fields");
            if (fieldsNode != null && !fieldsNode.isNull()) {
                if (!fieldsNode.isObject()) {
                    throw new IllegalArgumentException("fields must be a JSON object");
                }
                for (var entry : fieldsNode.properties()) {
                    setFields.put(entry.getKey(), entry.getValue());
                }
            }
            JsonNode clearNode = body.get("clear_fields");
            if (clearNode != null && !clearNode.isNull()) {
                if (!clearNode.isArray()) {
                    throw new IllegalArgumentException("clear_fields must be a JSON array of field paths");
                }
                for (JsonNode item : clearNode) {
                    if (item == null || !item.isString() || item.asString().isBlank()) {
                        throw new IllegalArgumentException("clear_fields entries must be non-blank strings");
                    }
                    clearFields.add(item.asString().strip());
                }
            }
        } else {
            for (var entry : body.properties()) {
                setFields.put(entry.getKey(), entry.getValue());
            }
        }

        return policyOverrideService.patchAndClearScope(
                parsedScope, scopeKey, setFields, clearFields, ADMIN_ACTOR);
    }

    @DeleteMapping("/{scopeType}/{scopeKey}")
    public ScopeResetResponse resetScope(
            @PathVariable("scopeType") String scopeType,
            @PathVariable("scopeKey") String scopeKey) {
        ScopeType parsedScope = ScopeType.fromWire(scopeType);
        policyOverrideService.resetScope(parsedScope, scopeKey);
        return new ScopeResetResponse(true, parsedScope, scopeKey);
    }

    @DeleteMapping("/{scopeType}/{scopeKey}/fields/{*fieldPath}")
    public ScopeProvenance resetField(
            @PathVariable("scopeType") String scopeType,
            @PathVariable("scopeKey") String scopeKey,
            @PathVariable("fieldPath") String fieldPath) {
        ScopeType parsedScope = ScopeType.fromWire(scopeType);
        String normalizedPath = normalizeWildcardPath(fieldPath);
        return policyOverrideService.resetField(parsedScope, scopeKey, normalizedPath);
    }

    @PostMapping("/reload")
    public PolicyReloadResponse reloadPolicies() {
        PolicyCatalogProvider.ReloadResult result = policyCatalogProvider.reload();
        List<QuarantineWarning> warnings = policyOverrideService.quarantineWarnings();
        return new PolicyReloadResponse(
                result.reloaded(),
                result.changed(),
                result.primaryProfiles(),
                result.modifiers(),
                result.chatOverrides(),
                result.reloadedAt(),
                result.error(),
                warnings);
    }

    @GetMapping("/export")
    public ResponseEntity<String> exportEffectiveYaml() {
        String yaml = policyOverrideService.exportEffectiveYaml();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(APPLICATION_YAML_UTF8);
        headers.setContentDisposition(
                ContentDisposition.attachment().filename("policies-effective.yaml").build());
        return ResponseEntity.ok().headers(headers).body(yaml);
    }

    private static String normalizeWildcardPath(String rawPath) {
        if (rawPath == null) {
            return "";
        }
        String trimmed = rawPath.strip();
        return trimmed.startsWith("/") ? trimmed.substring(1) : trimmed;
    }

    private static Map<String, List<FieldMetadata>> buildCanonicalSchema() {
        Map<String, List<FieldMetadata>> schema = new LinkedHashMap<>();
        for (ScopeType scopeType : ScopeType.values()) {
            List<FieldMetadata> list = new ArrayList<>();
            for (FieldSpec spec : PolicyOverrideSchema.fieldsFor(scopeType).values()) {
                boolean mcpWritable = scopeType == ScopeType.CHAT
                        && PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS.contains(spec.fieldPath());
                list.add(new FieldMetadata(
                        spec.fieldPath(),
                        spec.type().name().toLowerCase(Locale.ROOT),
                        enumValuesFor(spec.type()),
                        mcpWritable,
                        spec.description()));
            }
            schema.put(scopeType.dbValue(), List.copyOf(list));
        }
        return Map.copyOf(schema);
    }

    private static List<String> enumValuesFor(FieldType type) {
        return switch (type) {
            case POLICY_MODE -> Arrays.stream(PolicyMode.values()).map(PolicyMode::yamlValue).toList();
            case REASONING_EFFORT ->
                Arrays.stream(ReasoningEffort.values()).map(ReasoningEffort::yamlValue).toList();
            case CACHE_TTL -> Arrays.stream(CacheTtl.values()).map(CacheTtl::yamlValue).toList();
            case EARLY_READ_MODE ->
                Arrays.stream(EarlyReadMode.values()).map(EarlyReadMode::yamlValue).toList();
            case MEDIA_ACTION -> Arrays.stream(MediaAction.values()).map(MediaAction::yamlValue).toList();
            default -> null;
        };
    }

    public record PoliciesOverviewResponse(
            @JsonProperty("quarantine_warnings") List<QuarantineWarning> quarantineWarnings,
            @JsonProperty("defaults") ScopeProvenance defaults,
            @JsonProperty("primary_profiles") Map<String, ScopeProvenance> primaryProfiles,
            @JsonProperty("modifiers") Map<String, ScopeProvenance> modifiers,
            @JsonProperty("chat_overrides") Map<String, ScopeProvenance> chatOverrides,
            @JsonProperty("toolpacks") Map<String, List<String>> toolpacks,
            @JsonProperty("schema") Map<String, List<FieldMetadata>> schema) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FieldMetadata(
            @JsonProperty("field_path") String fieldPath,
            @JsonProperty("type") String type,
            @JsonProperty("enum_values") List<String> enumValues,
            @JsonProperty("mcp_writable") boolean mcpWritable,
            @JsonProperty("description") String description) {}

    public record ScopeResetResponse(
            @JsonProperty("reset") boolean reset,
            @JsonProperty("scope_type") ScopeType scopeType,
            @JsonProperty("scope_key") String scopeKey) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PolicyReloadResponse(
            @JsonProperty("reloaded") boolean reloaded,
            @JsonProperty("changed") boolean changed,
            @JsonProperty("primary_profiles") int primaryProfiles,
            @JsonProperty("modifiers") int modifiers,
            @JsonProperty("chat_overrides") int chatOverrides,
            @JsonProperty("reloaded_at") Instant reloadedAt,
            @JsonProperty("error") String error,
            @JsonProperty("quarantine_warnings") List<QuarantineWarning> quarantineWarnings) {}
}
