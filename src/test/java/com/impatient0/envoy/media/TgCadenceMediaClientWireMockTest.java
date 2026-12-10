package com.impatient0.envoy.media;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.json.JsonMapper;

class TgCadenceMediaClientWireMockTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private TgCadenceMediaClient client;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        client = new TgCadenceMediaClient(
                HttpClient.newHttpClient(),
                JSON_MAPPER,
                wireMock.baseUrl(),
                Duration.ofSeconds(5),
                1024);
    }

    @Test
    void downloadsFullMediaAndThumbOnlyDerivingBaseUrlAndParsingHeaders() throws Exception {
        byte[] audioBytes = "OggS-fake-voice".getBytes(StandardCharsets.UTF_8);
        wireMock.stubFor(get(urlEqualTo("/media/dialog/42"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "audio/ogg; codecs=opus")
                        .withHeader("X-Tg-Cadence-Media-Type", "voice")
                        .withHeader("X-Tg-Cadence-Thumb", "false")
                        .withHeader("Content-Disposition",
                                "inline; filename=\"fallback.ogg\"; filename*=UTF-8''%D0%B3%D0%BE%D0%BB%D0%BE%D1%81.ogg")
                        .withBody(audioBytes)));

        TgCadenceMediaClient.DownloadedMedia media = client.download(
                wireMock.baseUrl() + "/mcp/dialog/",
                "tok-dialog-42",
                42L,
                false);

        assertThat(media.bytes()).isEqualTo(audioBytes);
        assertThat(media.mimeType()).isEqualTo("audio/ogg");
        assertThat(media.mediaType()).isEqualTo("voice");
        assertThat(media.isThumb()).isFalse();
        assertThat(media.fileName()).isEqualTo("голос.ogg");

        wireMock.verify(getRequestedFor(urlEqualTo("/media/dialog/42"))
                .withHeader("Authorization", equalTo("Bearer tok-dialog-42")));

        byte[] thumbBytes = new byte[] {1, 2, 3, 4};
        wireMock.stubFor(get(urlEqualTo("/media/dialog/43?thumb_only=true"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "image/jpeg")
                        .withHeader("X-Tg-Cadence-Media-Type", "video")
                        .withHeader("X-Tg-Cadence-Thumb", "true")
                        .withHeader("Content-Disposition", "inline; filename=\"../../escape/thumb.jpg\"")
                        .withBody(thumbBytes)));

        TgCadenceMediaClient.DownloadedMedia thumb = client.download(null, "tok-dialog-43", 43L, true);
        assertThat(thumb.bytes()).isEqualTo(thumbBytes);
        assertThat(thumb.mimeType()).isEqualTo("image/jpeg");
        assertThat(thumb.mediaType()).isEqualTo("video");
        assertThat(thumb.isThumb()).isTrue();
        assertThat(thumb.fileName()).isEqualTo("thumb.jpg");
    }

    @Test
    void downloadsStickerStaticWebpAnimatedThumbAndRejectsInvalidIds() throws Exception {
        byte[] webpBytes = new byte[] {'R', 'I', 'F', 'F', 1, 2, 3};
        wireMock.stubFor(get(urlEqualTo("/media/sticker/stk-shiba-1"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "image/webp")
                        .withHeader("X-Tg-Cadence-Media-Type", "sticker")
                        .withHeader("X-Tg-Cadence-Thumb", "false")
                        .withBody(webpBytes)));

        TgCadenceMediaClient.DownloadedMedia staticSticker =
                client.downloadSticker("ro-token-1", "stk-shiba-1", false);
        assertThat(staticSticker.bytes()).isEqualTo(webpBytes);
        assertThat(staticSticker.mimeType()).isEqualTo("image/webp");
        assertThat(staticSticker.mediaType()).isEqualTo("sticker");
        assertThat(staticSticker.isThumb()).isFalse();
        wireMock.verify(getRequestedFor(urlEqualTo("/media/sticker/stk-shiba-1"))
                .withHeader("Authorization", equalTo("Bearer ro-token-1")));

        byte[] thumbJpeg = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
        wireMock.stubFor(get(urlEqualTo("/media/sticker/stk%3Acat%2B2?thumb_only=true"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "image/jpeg")
                        .withHeader("X-Tg-Cadence-Media-Type", "sticker")
                        .withHeader("X-Tg-Cadence-Thumb", "true")
                        .withBody(thumbJpeg)));

        TgCadenceMediaClient.DownloadedMedia animThumb =
                client.downloadSticker("ctrl-token-2", "stk:cat+2", true);
        assertThat(animThumb.bytes()).isEqualTo(thumbJpeg);
        assertThat(animThumb.mimeType()).isEqualTo("image/jpeg");
        assertThat(animThumb.mediaType()).isEqualTo("sticker");
        assertThat(animThumb.isThumb()).isTrue();
        wireMock.verify(getRequestedFor(urlEqualTo("/media/sticker/stk%3Acat%2B2?thumb_only=true"))
                .withHeader("Authorization", equalTo("Bearer ctrl-token-2")));

        wireMock.stubFor(get(urlEqualTo("/media/sticker/stk-missing?thumb_only=true"))
                .willReturn(aResponse()
                        .withStatus(404)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"sticker_not_found\",\"detail\":\"missing\"}")));

        assertThatThrownBy(() -> client.downloadSticker("ro-token-1", "stk-missing", true))
                .isInstanceOf(TgCadenceMediaClient.MediaDownloadException.class)
                .satisfies(ex -> {
                    var dlEx = (TgCadenceMediaClient.MediaDownloadException) ex;
                    assertThat(dlEx.statusCode()).isEqualTo(404);
                    assertThat(dlEx.reason()).isEqualTo("sticker_not_found");
                });

        for (String invalid : new String[] {null, "", "   ", ".", "..", "a..b", "a/b", "a\\b", "a b", "a\nb"}) {
            assertThatThrownBy(() -> client.downloadSticker("ro-token-1", invalid, true))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void enforcesStreamingByteCapAndSurfacesTgCadenceErrors() {
        byte[] oversized = new byte[2048];
        wireMock.stubFor(get(urlEqualTo("/media/dialog/99"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/octet-stream")
                        .withBody(oversized)));

        assertThatThrownBy(() -> client.download(wireMock.baseUrl() + "/mcp/dialog", "tok", 99L, false))
                .isInstanceOf(TgCadenceMediaClient.MediaDownloadException.class)
                .satisfies(ex -> {
                    var dlEx = (TgCadenceMediaClient.MediaDownloadException) ex;
                    assertThat(dlEx.oversized()).isTrue();
                    assertThat(dlEx.statusCode()).isEqualTo(413);
                    assertThat(dlEx.reason()).isEqualTo("media_too_large");
                });

        wireMock.stubFor(get(urlEqualTo("/media/dialog/100"))
                .willReturn(aResponse()
                        .withStatus(413)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"media_too_large\",\"detail\":\"too big\"}")));

        assertThatThrownBy(() -> client.download(wireMock.baseUrl(), "tok", 100L, false))
                .isInstanceOf(TgCadenceMediaClient.MediaDownloadException.class)
                .satisfies(ex -> {
                    var dlEx = (TgCadenceMediaClient.MediaDownloadException) ex;
                    assertThat(dlEx.oversized()).isTrue();
                    assertThat(dlEx.statusCode()).isEqualTo(413);
                    assertThat(dlEx.reason()).isEqualTo("media_too_large");
                });
    }

    @Test
    void deserializesViewportFocusFieldsWithBackwardCompatibleDefaults() throws Exception {
        String readJsonPresent = """
                {
                  "chat_id": 101,
                  "display_name": "Alice",
                  "is_typing": false,
                  "unread_count": 1,
                  "human_active_in_chat_recently": false,
                  "last_human_message_at": 1764319900,
                  "has_more": false,
                  "daemon_in_chat": true,
                  "last_daemon_in_chat_at": 1764320005,
                  "messages": []
                }
                """;
        ReadChatResponse presentRead = JSON_MAPPER.readValue(readJsonPresent, ReadChatResponse.class);
        assertThat(presentRead.daemonInChat()).isTrue();
        assertThat(presentRead.lastDaemonInChatAt()).isEqualTo(1_764_320_005L);
        assertThat(presentRead.lastHumanMessageAt()).isEqualTo(1_764_319_900L);

        String readJsonAbsent = """
                {
                  "chat_id": 101,
                  "display_name": "Alice",
                  "is_typing": false,
                  "unread_count": 0,
                  "human_active_in_chat_recently": false,
                  "has_more": false,
                  "messages": []
                }
                """;
        ReadChatResponse absentRead = JSON_MAPPER.readValue(readJsonAbsent, ReadChatResponse.class);
        assertThat(absentRead.daemonInChat()).isFalse();
        assertThat(absentRead.lastDaemonInChatAt()).isNull();
        assertThat(absentRead.lastHumanMessageAt()).isNull();

        String webhookJsonPresent = """
                {
                  "event": "peer_message",
                  "chat_id": 202,
                  "display_name": "Bob",
                  "unread_count": 1,
                  "daemon_in_chat": false,
                  "last_daemon_in_chat_at": 1764320008
                }
                """;
        IncomingBurstWebhookPayload webhook =
                JSON_MAPPER.readValue(webhookJsonPresent, IncomingBurstWebhookPayload.class);
        assertThat(webhook.daemonInChat()).isFalse();
        assertThat(webhook.lastDaemonInChatAt()).isEqualTo(1_764_320_008L);
        assertThat(webhook.toString()).contains("lastDaemonInChatAt=1764320008");
    }
}
