package com.impatient0.envoy.admin;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.admin.livemonitor.LiveContactQueryService;
import com.impatient0.envoy.runner.OwnerProfileService;
import com.impatient0.envoy.runner.OwnerProfileService.OwnerProfileMutationResult;
import com.impatient0.envoy.runner.OwnerProfileService.OwnerProfileSnapshot;
import com.impatient0.envoy.testsupport.AdminTestFixtures;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.json.JsonMapper;

@WebMvcTest({
        AdminAuthController.class,
        AdminOwnerProfileController.class,
        AdminExceptionHandler.class
})
@Import({
        AdminOwnerProfileControllerMockMvcTest.MockServicesConfig.class,
        AdminTestFixtures.WebMvcSupportConfiguration.class,
        AdminConfiguration.class
})
@TestPropertySource(properties = {
        "envoy.admin.token=test-admin-secret",
        "envoy.admin.ui-enabled=false",
        "envoy.admin.cookie-secure=auto",
        "envoy.admin.session-ttl=1h"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AdminOwnerProfileControllerMockMvcTest {

    private static final String ADMIN_TOKEN = "test-admin-secret";
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OwnerProfileService ownerProfileService;

    @TestConfiguration
    static class MockServicesConfig {

        @Bean
        Clock clock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }

        @Bean
        JsonMapper jsonMapper() {
            return JsonMapper.builder().build();
        }

        @Bean
        OwnerProfileService ownerProfileService() {
            return mock(OwnerProfileService.class);
        }

        @Bean
        LiveContactQueryService liveContactQueryService() {
            return mock(LiveContactQueryService.class);
        }
    }

    @Test
    void enforcesAuthCsrfAndValidationAndSupportsGetPutDelete() throws Exception {
        mockMvc.perform(get("/admin/api/owner-profile"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(ownerProfileService);

        MvcResult login = mockMvc.perform(post("/admin/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookie = extractSessionCookie(login);

        // Cookie PUT without CSRF header -> 403
        mockMvc.perform(put("/admin/api/owner-profile")
                        .cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"abc\"}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(ownerProfileService);

        // GET baseline view
        when(ownerProfileService.inspect()).thenReturn(new OwnerProfileSnapshot(
                "Baseline",
                "Baseline",
                true,
                false,
                "file",
                null,
                null,
                2,
                3));
        mockMvc.perform(get("/admin/api/owner-profile").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effective_content").value("Baseline"))
                .andExpect(jsonPath("$.baseline_content").value("Baseline"))
                .andExpect(jsonPath("$.baseline_exists").value(true))
                .andExpect(jsonPath("$.overridden").value(false))
                .andExpect(jsonPath("$.source").value("file"))
                .andExpect(jsonPath("$.updated_at").doesNotExist())
                .andExpect(jsonPath("$.updated_by").doesNotExist())
                .andExpect(jsonPath("$.estimated_tokens").value(2))
                .andExpect(jsonPath("$.active_cache_sessions").value(3));

        // PUT missing content -> 400
        mockMvc.perform(put("/admin/api/owner-profile")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("content must not be null"));

        // PUT with default evict_active_sessions=false and empty string ""
        when(ownerProfileService.saveOverride("", false, "admin")).thenReturn(new OwnerProfileMutationResult(
                "",
                "Baseline",
                true,
                true,
                "sqlite",
                NOW,
                "admin",
                0,
                3,
                0));
        mockMvc.perform(put("/admin/api/owner-profile")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effective_content").value(""))
                .andExpect(jsonPath("$.overridden").value(true))
                .andExpect(jsonPath("$.source").value("sqlite"))
                .andExpect(jsonPath("$.updated_by").value("admin"))
                .andExpect(jsonPath("$.evicted_sessions").value(0));
        verify(ownerProfileService).saveOverride(eq(""), eq(false), eq("admin"));

        // PUT with evict_active_sessions=true
        when(ownerProfileService.saveOverride("New rule", true, "admin")).thenReturn(new OwnerProfileMutationResult(
                "New rule",
                "Baseline",
                true,
                true,
                "sqlite",
                NOW,
                "admin",
                2,
                0,
                3));
        mockMvc.perform(put("/admin/api/owner-profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"New rule\",\"evict_active_sessions\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effective_content").value("New rule"))
                .andExpect(jsonPath("$.active_cache_sessions").value(0))
                .andExpect(jsonPath("$.evicted_sessions").value(3));
        verify(ownerProfileService).saveOverride(eq("New rule"), eq(true), eq("admin"));

        // DELETE default evict_active_sessions=false
        when(ownerProfileService.resetOverride(false)).thenReturn(new OwnerProfileMutationResult(
                "Baseline",
                "Baseline",
                true,
                false,
                "file",
                null,
                null,
                2,
                2,
                0));
        mockMvc.perform(delete("/admin/api/owner-profile")
                        .cookie(cookie)
                        .header("X-Envoy-Admin-Request", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.overridden").value(false))
                .andExpect(jsonPath("$.source").value("file"))
                .andExpect(jsonPath("$.updated_at").doesNotExist())
                .andExpect(jsonPath("$.evicted_sessions").value(0));
        verify(ownerProfileService).resetOverride(false);

        // DELETE with evict_active_sessions=true
        when(ownerProfileService.resetOverride(true)).thenReturn(new OwnerProfileMutationResult(
                "Baseline",
                "Baseline",
                true,
                false,
                "file",
                null,
                null,
                2,
                0,
                2));
        mockMvc.perform(delete("/admin/api/owner-profile?evict_active_sessions=true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evicted_sessions").value(2))
                .andExpect(jsonPath("$.active_cache_sessions").value(0));
        verify(ownerProfileService).resetOverride(true);
    }

    private static Cookie extractSessionCookie(MvcResult loginResult) {
        String setCookie = loginResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        int start = setCookie.indexOf(AdminSessionSigner.COOKIE_NAME + "=") + AdminSessionSigner.COOKIE_NAME.length() + 1;
        int end = setCookie.indexOf(';', start);
        String token = end < 0 ? setCookie.substring(start) : setCookie.substring(start, end);
        return new Cookie(AdminSessionSigner.COOKIE_NAME, token);
    }
}
