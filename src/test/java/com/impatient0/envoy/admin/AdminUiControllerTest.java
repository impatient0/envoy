package com.impatient0.envoy.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.testsupport.AdminTestFixtures;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AdminUiControllerTest {

    private static final String FAKE_INDEX_HTML = "<!doctype html><html><body><div id=\"root\"></div></body></html>";

    private static ResourceLoader inMemoryIndexLoader() {
        return new DefaultResourceLoader() {
            @Override
            public Resource getResource(String location) {
                if ("classpath:/static/admin/index.html".equals(location)) {
                    return new ByteArrayResource(FAKE_INDEX_HTML.getBytes(StandardCharsets.UTF_8));
                }
                return super.getResource(location);
            }
        };
    }

    @Test
    void servesSpaIndexWithStrictSecurityHeadersWhenUiEnabled() throws Exception {
        EnvoyAdminProperties props = AdminTestFixtures.adminProperties("secret-token", true, null, null);
        AdminUiController controller = new AdminUiController(props, inMemoryIndexLoader());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new EnvoyAdminUiFilter(props))
                .build();

        for (String route : new String[] {
            "/admin", "/admin/", "/admin/owner-profile", "/admin/defaults", "/admin/profiles",
            "/admin/modifiers", "/admin/style-library", "/admin/style-library/warm-casual",
            "/admin/contacts", "/admin/contacts/123456", "/admin/toolpacks", "/admin/quarantine"
        }) {
            mvc.perform(get(route))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                    .andExpect(content().string(FAKE_INDEX_HTML))
                    .andExpect(header().string("Cache-Control", "no-cache"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(header().string("Referrer-Policy", "no-referrer"))
                    .andExpect(header().string("Content-Security-Policy", EnvoyAdminUiFilter.UI_CSP));
        }
    }

    @Test
    void returns404OnUiRoutesAndAssetsWhenUiDisabledWhileLeavingApiUntouched() throws Exception {
        EnvoyAdminProperties props = AdminTestFixtures.adminProperties("secret-token", false, null, null);
        AdminUiController uiController = new AdminUiController(props, inMemoryIndexLoader());
        AdminAuthController authController = new AdminAuthController(
                props, new AdminSessionSigner(props, java.time.Clock.systemUTC()),
                AdminTestFixtures.loginRateLimiter(java.time.Clock.systemUTC()));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(uiController, authController)
                .addFilters(new EnvoyAdminUiFilter(props))
                .build();

        mvc.perform(get("/admin")).andExpect(status().isNotFound());
        mvc.perform(get("/admin/owner-profile")).andExpect(status().isNotFound());
        mvc.perform(get("/admin/style-library")).andExpect(status().isNotFound());
        mvc.perform(get("/admin/contacts/123456")).andExpect(status().isNotFound());
        mvc.perform(get("/admin/assets/index.js")).andExpect(status().isNotFound());

        // /admin/api/** must remain accessible when UI is disabled (ADR 0007 §6).
        mvc.perform(get("/admin/api/auth/session")).andExpect(status().isOk());
    }

    @Test
    void everyCanonicalSchemaFieldHasNonBlankDescription() {
        for (var scope : com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType.values()) {
            for (var spec : com.impatient0.envoy.policy.PolicyOverrideSchema.fieldsFor(scope).values()) {
                org.assertj.core.api.Assertions.assertThat(spec.description())
                        .as("Description for %s.%s", scope.dbValue(), spec.fieldPath())
                        .isNotBlank();
            }
        }
    }
}
