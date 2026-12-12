package com.impatient0.envoy.admin;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Duration;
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

@WebMvcTest({
        AdminAuthController.class,
        AdminStickersController.class,
        AdminExceptionHandler.class
})
@Import({AdminConfiguration.class, AdminStickersControllerMockMvcTest.MockServicesConfig.class})
@TestPropertySource(properties = {
        "envoy.admin.token=test-admin-secret",
        "envoy.admin.ui-enabled=false",
        "envoy.admin.cookie-secure=auto",
        "envoy.admin.session-ttl=1h"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AdminStickersControllerMockMvcTest {

    private static final String ADMIN_TOKEN = "test-admin-secret";
    private static final String RO_TOKEN = "test-ro-token";
    private static final String CONTROL_TOKEN = "test-control-token";
    private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TgCadenceMediaClient mediaClient;

    @TestConfiguration
    static class MockServicesConfig {

        @Bean
        Clock clock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }

        @Bean
        TgCadenceMediaClient tgCadenceMediaClient() {
            return mock(TgCadenceMediaClient.class);
        }

        @Bean
        com.impatient0.envoy.admin.livemonitor.LiveContactQueryService liveContactQueryService() {
            return mock(com.impatient0.envoy.admin.livemonitor.LiveContactQueryService.class);
        }

        @Bean
        TgCadenceMcpProperties tgCadenceMcpProperties() {
            return new TgCadenceMcpProperties(
                    "http://127.0.0.1:8765",
                    CONTROL_TOKEN,
                    RO_TOKEN,
                    Duration.ofSeconds(5),
                    Duration.ofSeconds(15));
        }
    }

    @Test
    void requiresAuthenticationAndAllowsCookieWithoutCsrfForGet() throws Exception {
        mockMvc.perform(get("/admin/api/stickers/stk-shiba-1/thumbnail"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        verifyNoInteractions(mediaClient);

        MvcResult loginResult = mockMvc.perform(post("/admin/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie sessionCookie = loginResult.getResponse().getCookie(AdminSessionSigner.COOKIE_NAME);

        byte[] pngBytes = new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
        when(mediaClient.downloadSticker(RO_TOKEN, "stk-shiba-1", true))
                .thenReturn(new TgCadenceMediaClient.DownloadedMedia(
                        pngBytes, "image/png", "sticker", null, true));

        mockMvc.perform(get("/admin/api/stickers/stk-shiba-1/thumbnail")
                        .cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andExpect(content().bytes(pngBytes))
                .andExpect(header().stringValues(HttpHeaders.CACHE_CONTROL, "private, max-age=86400"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));
    }

    @Test
    void returnsWebpWithPrivateCacheControlAndOverridesFilterNoStore() throws Exception {
        byte[] webpBytes = new byte[] {'R', 'I', 'F', 'F', 1, 2, 3, 4, 'W', 'E', 'B', 'P'};
        when(mediaClient.downloadSticker(RO_TOKEN, "stk-webp-1", true))
                .thenReturn(new TgCadenceMediaClient.DownloadedMedia(
                        webpBytes, "image/webp", "sticker", "sticker.webp", false));

        mockMvc.perform(get("/admin/api/stickers/stk-webp-1/thumbnail")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/webp"))
                .andExpect(content().bytes(webpBytes))
                .andExpect(header().stringValues(HttpHeaders.CACHE_CONTROL, "private, max-age=86400"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

        verify(mediaClient).downloadSticker(eq(RO_TOKEN), eq("stk-webp-1"), eq(true));
    }

    @Test
    void mapsUpstreamNotFoundTo404AndDisallowedMimeTo415AndTransportErrorsTo502Or503() throws Exception {
        when(mediaClient.downloadSticker(RO_TOKEN, "stk-missing", true))
                .thenThrow(new TgCadenceMediaClient.MediaDownloadException(
                        404, "sticker_not_found", false, "unknown sticker"));

        mockMvc.perform(get("/admin/api/stickers/stk-missing/thumbnail")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("sticker_not_found"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        when(mediaClient.downloadSticker(RO_TOKEN, "stk-no-thumb", true))
                .thenThrow(new TgCadenceMediaClient.MediaDownloadException(
                        404, "media_unavailable", false, "no static preview"));

        mockMvc.perform(get("/admin/api/stickers/stk-no-thumb/thumbnail")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("media_unavailable"));

        when(mediaClient.downloadSticker(RO_TOKEN, "stk-svg", true))
                .thenReturn(new TgCadenceMediaClient.DownloadedMedia(
                        "<svg/>".getBytes(), "image/svg+xml", "sticker", null, true));

        mockMvc.perform(get("/admin/api/stickers/stk-svg/thumbnail")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.error").exists())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        when(mediaClient.downloadSticker(RO_TOKEN, "stk-html", true))
                .thenReturn(new TgCadenceMediaClient.DownloadedMedia(
                        "<html/>".getBytes(), "text/html", "sticker", null, true));

        mockMvc.perform(get("/admin/api/stickers/stk-html/thumbnail")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isUnsupportedMediaType());

        when(mediaClient.downloadSticker(RO_TOKEN, "stk-down", true))
                .thenThrow(new TgCadenceMediaClient.MediaDownloadException(
                        0, "transport_error", false, "connection refused"));

        mockMvc.perform(get("/admin/api/stickers/stk-down/thumbnail")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadGateway());

        when(mediaClient.downloadSticker(RO_TOKEN, "stk-unavailable", true))
                .thenThrow(new TgCadenceMediaClient.MediaDownloadException(
                        503, "adapter_unavailable", false, "adapter down"));

        mockMvc.perform(get("/admin/api/stickers/stk-unavailable/thumbnail")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void rejectsInvalidStickerIdsWithBadRequest() throws Exception {
        for (String invalidId : new String[] {"a..b", " ", "a\tb", "bad\\id"}) {
            mockMvc.perform(get("/admin/api/stickers/{stickerId}/thumbnail", invalidId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").exists());
        }
        mockMvc.perform(get(java.net.URI.create("/admin/api/stickers/bad%2Fid/thumbnail"))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
        verifyNoInteractions(mediaClient);
    }

    @Test
    void fallsBackToControlTokenAndReturns503WhenUnconfigured() throws Exception {
        TgCadenceMediaClient mockClient = mock(TgCadenceMediaClient.class);
        TgCadenceMcpProperties controlOnlyProps = new TgCadenceMcpProperties(
                "http://127.0.0.1:8765",
                CONTROL_TOKEN,
                "   ",
                Duration.ofSeconds(5),
                Duration.ofSeconds(15));
        byte[] gifBytes = new byte[] {'G', 'I', 'F', '8', '9', 'a'};
        when(mockClient.downloadSticker(CONTROL_TOKEN, "stk-gif-1", true))
                .thenReturn(new TgCadenceMediaClient.DownloadedMedia(
                        gifBytes, "image/gif", "sticker", null, true));

        AdminStickersController fallbackController = new AdminStickersController(mockClient, controlOnlyProps);
        var resp = fallbackController.getStickerThumbnail(
                "stk-gif-1", new org.springframework.mock.web.MockHttpServletResponse());
        org.assertj.core.api.Assertions.assertThat(resp.getStatusCode().value()).isEqualTo(200);
        verify(mockClient).downloadSticker(CONTROL_TOKEN, "stk-gif-1", true);

        TgCadenceMcpProperties noTokensProps = new TgCadenceMcpProperties(
                "http://127.0.0.1:8765", "", "", Duration.ofSeconds(5), Duration.ofSeconds(15));
        AdminStickersController unconfiguredController = new AdminStickersController(mockClient, noTokensProps);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> unconfiguredController.getStickerThumbnail(
                        "stk-gif-1", new org.springframework.mock.web.MockHttpServletResponse()))
                .isInstanceOf(IllegalStateException.class);
    }
}
