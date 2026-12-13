package com.impatient0.envoy.admin;

import java.util.Objects;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Serves the embedded React + TypeScript + Vite Dashboard SPA entrypoint
 * ({@code classpath:/static/admin/index.html}) for client-side History API routes under
 * {@code /admin} when {@code envoy.admin.ui-enabled=true} (ADR 0007 §6).
 */
@Controller
public class AdminUiController {

    private static final String INDEX_LOCATION = "classpath:/static/admin/index.html";

    private final EnvoyAdminProperties properties;
    private final ResourceLoader resourceLoader;

    public AdminUiController(EnvoyAdminProperties properties, ResourceLoader resourceLoader) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.resourceLoader = Objects.requireNonNull(resourceLoader, "resourceLoader must not be null");
    }

    @GetMapping(
            value = {
                "/admin",
                "/admin/",
                "/admin/owner-profile",
                "/admin/defaults",
                "/admin/profiles",
                "/admin/modifiers",
                "/admin/style-library",
                "/admin/style-library/{slug}",
                "/admin/contacts",
                "/admin/contacts/{chatId}",
                "/admin/toolpacks",
                "/admin/quarantine"
            },
            produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<Resource> serveSpaIndex() {
        if (!properties.uiEnabled()) {
            return ResponseEntity.notFound().build();
        }
        Resource index = resourceLoader.getResource(INDEX_LOCATION);
        if (!index.exists()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noCache())
                .contentType(MediaType.TEXT_HTML)
                .body(index);
    }
}
