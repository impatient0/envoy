package com.impatient0.envoy.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.llm.ModelCatalogService;
import com.impatient0.envoy.llm.ModelCatalogService.ModelCatalogResponse;
import com.impatient0.envoy.llm.ModelCatalogService.RefreshModelsResponse;
import java.util.Objects;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Authenticated Admin REST endpoints for querying the lazy SQLite-cached LLM provider model
 * catalog and triggering on-demand coalesced refreshes (ADR 0019 §4).
 */
@RestController
@RequestMapping("/admin/api/models")
public class AdminModelsController {

    private final ModelCatalogService modelCatalogService;

    public AdminModelsController(ModelCatalogService modelCatalogService) {
        this.modelCatalogService = Objects.requireNonNull(
                modelCatalogService, "modelCatalogService must not be null");
    }

    @GetMapping
    public ModelCatalogResponse getModels(
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "capability", required = false) String capability,
            @RequestParam(value = "provider", required = false) String provider,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return modelCatalogService.queryModels(query, capability, provider, limit);
    }

    @PostMapping("/refresh")
    public RefreshModelsResponse refreshModels(
            @RequestBody(required = false) RefreshModelsRequest request) {
        String provider = request == null ? null : request.provider();
        return modelCatalogService.refresh(provider);
    }

    public record RefreshModelsRequest(
            @JsonProperty("provider") String provider) {}
}
