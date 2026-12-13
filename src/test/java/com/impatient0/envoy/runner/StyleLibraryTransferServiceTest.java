package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.StyleLibraryService.SaveRequest;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryConflictException;
import com.impatient0.envoy.runner.StyleLibraryTransferService.ExportBundle;
import com.impatient0.envoy.runner.StyleLibraryTransferService.ImportResult;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StyleLibraryRepository;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class StyleLibraryTransferServiceTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-13T12:00:00Z");
    private static final String RO_TOKEN = "wiremock-ro-token";

    @RegisterExtension
    WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private DataSource dataSource;
    private CacheSessionStore sessionStore;
    private CompositePolicyCatalogProvider catalogProvider;
    private StyleLibraryService libraryService;
    private TgCadenceMediaClient mediaClient;
    private StyleLibraryTransferService transferService;

    @BeforeEach
    void setUp() {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("transfer-test.db");
        StateConfiguration stateConfig = new StateConfiguration();
        dataSource = stateConfig.dataSource(jdbcUrl, 4, "transfer-test");
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        PolicyLoader policyLoader = new PolicyLoader();
        PolicyOverrideRepository overrideRepo = stateConfig.policyOverrideRepository(jdbi);
        ChatSettingsRepository chatSettingsRepo = stateConfig.chatSettingsRepository(jdbi);
        StickerVisualCacheRepository visualCacheRepo = stateConfig.stickerVisualCacheRepository(jdbi);
        StyleLibraryRepository libraryRepo = stateConfig.styleLibraryRepository(jdbi);
        sessionStore = new CacheSessionStore();
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);

        PolicyCatalog baseline = policyLoader.load(Path.of("config/policies.yaml"));
        catalogProvider = new CompositePolicyCatalogProvider(
                PolicyCatalogProvider.staticCatalog(baseline),
                overrideRepo,
                libraryRepo,
                policyLoader,
                JSON_MAPPER,
                clock);
        libraryService = new StyleLibraryService(
                libraryRepo,
                catalogProvider,
                overrideRepo,
                chatSettingsRepo,
                visualCacheRepo,
                sessionStore,
                jdbi,
                JSON_MAPPER,
                clock);

        mediaClient = new TgCadenceMediaClient(
                HttpClient.newHttpClient(),
                JSON_MAPPER,
                wireMock.baseUrl(),
                Duration.ofSeconds(5),
                1024 * 1024);
        TgCadenceMcpProperties mcpProperties = new TgCadenceMcpProperties(
                wireMock.baseUrl(), "", RO_TOKEN, Duration.ofSeconds(2), Duration.ofSeconds(5));
        transferService = new StyleLibraryTransferService(
                libraryService, mediaClient, mcpProperties, JSON_MAPPER, clock);
    }

    @AfterEach
    void tearDown() {
        if (dataSource instanceof HikariDataSource hikari) {
            hikari.close();
        }
    }

    @Test
    void exportOmitsStickersByDefaultAndIncludesWhenRequested() throws Exception {
        CuratedStyleProfile curated = new CuratedStyleProfile(
                List.of("Short warm replies"),
                List.of(new CuratedStyleExcerpt("c1_s1", "reply", null, List.of(
                        McpFixtures.styleCandidateMessage(1L, "peer", 100L, "ready?", null, null, null, List.of()),
                        McpFixtures.styleCandidateMessage(2L, "owner", 110L, "yep!", 1L, null, null, List.of())))),
                List.of("👍"),
                List.of("🔥"));
        CuratedPragmaticsProfile pragmatics = new CuratedPragmaticsProfile(
                List.of(new CuratedStickerEntry("stk-1", "pack", "😄", false, 4, "Greeting", "warm", false)),
                List.of(new CuratedEmojiEntry("👍", 5, "Ack", false)),
                List.of(new CuratedReactionEntry("🔥", 2, "Hype", false)));
        libraryService.create("client-warm", new SaveRequest(
                "Client Warm",
                "Warm client baseline",
                curated,
                new StyleMetrics(1.2, 16.0, 0.4, 0.2, 0.1, 0.05, 0.1),
                pragmatics,
                JSON_MAPPER.createObjectNode().put("source_chat_count", 2),
                "openai/gpt-curator"));

        ExportBundle withoutStickers = transferService.exportBundle("client-warm", false);
        assertThat(withoutStickers.schemaVersion()).isEqualTo(1);
        assertThat(withoutStickers.exportedAt()).isEqualTo(T0);
        assertThat(withoutStickers.styleProfile().slug()).isEqualTo("client-warm");
        assertThat(withoutStickers.styleProfile().pragmatics().stickers()).isNull();
        assertThat(withoutStickers.styleProfile().pragmatics().emojis()).hasSize(1);
        assertThat(withoutStickers.styleProfile().pragmatics().reactions()).hasSize(1);

        JsonNode jsonNoStickers = JSON_MAPPER.readTree(JSON_MAPPER.writeValueAsString(withoutStickers));
        assertThat(jsonNoStickers.get("style_profile").get("pragmatics").has("stickers")).isFalse();

        ExportBundle withStickers = transferService.exportBundle("client-warm", true);
        assertThat(withStickers.styleProfile().pragmatics().stickers()).hasSize(1);
        assertThat(withStickers.styleProfile().pragmatics().stickers().getFirst().stickerId())
                .isEqualTo("stk-1");
    }

    @Test
    void importProbesStickersOverWireMockHandlesDryRunCollisionOverwriteAndMissingConnector() throws Exception {
        wireMock.stubFor(get(urlEqualTo("/media/sticker/stk-present?thumb_only=true"))
                .withHeader("Authorization", equalTo("Bearer " + RO_TOKEN))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "image/webp")
                        .withBody(new byte[] {1, 2, 3})));
        wireMock.stubFor(get(urlEqualTo("/media/sticker/stk-missing?thumb_only=true"))
                .withHeader("Authorization", equalTo("Bearer " + RO_TOKEN))
                .willReturn(aResponse()
                        .withStatus(404)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"sticker_not_found\"}")));

        String bundleJson = """
                {
                  "schema_version": 1,
                  "exported_at": "2026-12-13T10:00:00Z",
                  "style_profile": {
                    "slug": "imported-voice",
                    "name": "Imported Voice",
                    "description": "Portable test bundle",
                    "curated": {
                      "pragmatic_notes": ["Crisp lowercase"],
                      "excerpts": [],
                      "top_emojis": ["👍"],
                      "top_reactions": []
                    },
                    "pragmatics": {
                      "stickers": [
                        {
                          "sticker_id": "stk-present",
                          "sticker_set_name": "pack",
                          "sticker_emoji": "😎",
                          "animated": false,
                          "owner_send_count": 3,
                          "when_to_use": "Playful ack",
                          "tone": "chill",
                          "disabled": false
                        },
                        {
                          "sticker_id": "stk-missing",
                          "sticker_set_name": "other_pack",
                          "sticker_emoji": "😭",
                          "animated": true,
                          "owner_send_count": 2,
                          "when_to_use": "Dramatic fail",
                          "tone": "dramatic",
                          "disabled": false
                        }
                      ],
                      "emojis": [],
                      "reactions": []
                    }
                  }
                }
                """;
        byte[] bytes = bundleJson.getBytes(StandardCharsets.UTF_8);

        // dry_run=true previews without persisting and disables missing sticker with warning.
        ImportResult dryPreview = transferService.importBundle(bytes, true, null, false);
        assertThat(dryPreview.dryRun()).isTrue();
        assertThat(dryPreview.persisted()).isFalse();
        assertThat(dryPreview.collision()).isFalse();
        assertThat(dryPreview.resolvedSlug()).isEqualTo("imported-voice");
        assertThat(dryPreview.warnings()).hasSize(1);
        assertThat(dryPreview.warnings().getFirst()).contains("stk-missing");
        assertThat(dryPreview.profile().pragmatics().stickers().get(0).disabled()).isFalse();
        assertThat(dryPreview.profile().pragmatics().stickers().get(1).disabled()).isTrue();
        assertThat(libraryService.existsBySlug("imported-voice")).isFalse();

        // dry_run=false persists imported profile.
        ImportResult committed = transferService.importBundle(bytes, false, null, false);
        assertThat(committed.persisted()).isTrue();
        assertThat(libraryService.existsBySlug("imported-voice")).isTrue();
        assertThat(libraryService.findBySlug("imported-voice").orElseThrow()
                .pragmatics().stickers().get(1).disabled()).isTrue();

        // Collision without overwrite -> 409 Conflict; dry_run=true reports collision=true without failing.
        ImportResult dryCollision = transferService.importBundle(bytes, true, null, false);
        assertThat(dryCollision.collision()).isTrue();
        assertThatThrownBy(() -> transferService.importBundle(bytes, false, null, false))
                .isInstanceOf(StyleLibraryConflictException.class);

        // target_slug override imports alongside existing profile cleanly.
        ImportResult renamed = transferService.importBundle(bytes, false, "imported-copy", false);
        assertThat(renamed.persisted()).isTrue();
        assertThat(renamed.originalSlug()).isEqualTo("imported-voice");
        assertThat(renamed.resolvedSlug()).isEqualTo("imported-copy");
        assertThat(renamed.collision()).isFalse();
        assertThat(libraryService.existsBySlug("imported-copy")).isTrue();

        // overwrite=true updates existing profile and evicts active CacheSession bound to library:imported-voice.
        PolicyResolver resolver = new PolicyResolver(catalogProvider);
        var policy = resolver.resolve(501L, List.of("friend"));
        var baseFp = CacheSession.SessionFingerprint.of(policy, List.of());
        sessionStore.put(RunnerFixtures.cacheSession(
                501L, "s-501", "tg-501",
                new CacheSession.SessionFingerprint(
                        baseFp.primaryTag(), baseFp.mode(), baseFp.model(), baseFp.toolpack(),
                        baseFp.cacheTtl(), "library:imported-voice", baseFp.instructions(), baseFp.activeDirectiveIds()),
                null, "b1", "b2", 1L, 1L, 100L, Map.of(), List.of(), T0));

        ImportResult overwritten = transferService.importBundle(bytes, false, null, true);
        assertThat(overwritten.persisted()).isTrue();
        assertThat(overwritten.collision()).isTrue();
        assertThat(overwritten.overwrite()).isTrue();
        assertThat(sessionStore.peek(501L)).isEmpty();
    }

    @Test
    void importCapsStickerProbesAt30AndDisablesStickersWhenTokenUnavailable() throws Exception {
        wireMock.stubFor(get(urlPathMatching("/media/sticker/.*"))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {1, 2})));

        List<CuratedStickerEntry> manyStickers = new ArrayList<>();
        for (int i = 1; i <= 35; i++) {
            manyStickers.add(new CuratedStickerEntry(
                    "stk-" + i, "pack", "🔥", false, 1, "When excited", "hype", false));
        }
        String json = JSON_MAPPER.writeValueAsString(Map.of(
                "schema_version", 1,
                "style_profile", Map.of(
                        "slug", "many-stickers",
                        "name", "Many Stickers",
                        "description", "",
                        "curated", Map.of("pragmatic_notes", List.of("Hype"), "excerpts", List.of()),
                        "pragmatics", Map.of("stickers", manyStickers, "emojis", List.of(), "reactions", List.of()))));

        ImportResult result = transferService.importBundle(
                json.getBytes(StandardCharsets.UTF_8), true, null, false);
        wireMock.verify(30, getRequestedFor(urlPathMatching("/media/sticker/.*")));
        assertThat(result.warnings()).anyMatch(w -> w.contains("30"));
        assertThat(result.profile().pragmatics().stickers().subList(0, 30))
                .allMatch(s -> !s.disabled());
        assertThat(result.profile().pragmatics().stickers().subList(30, 35))
                .allMatch(CuratedStickerEntry::disabled);

        // When ro_token and control_token are absent, disables all imported stickers with warning.
        StyleLibraryTransferService noTokenTransfer = new StyleLibraryTransferService(
                libraryService,
                mediaClient,
                new TgCadenceMcpProperties(wireMock.baseUrl(), "", "", Duration.ofSeconds(2), Duration.ofSeconds(5)),
                JSON_MAPPER,
                Clock.fixed(T0, ZoneOffset.UTC));
        ImportResult noTokenRes = noTokenTransfer.importBundle(
                json.getBytes(StandardCharsets.UTF_8), true, null, false);
        assertThat(noTokenRes.profile().pragmatics().stickers()).allMatch(CuratedStickerEntry::disabled);
        assertThat(noTokenRes.warnings()).anyMatch(w -> w.contains("ro_token"));
    }

    @Test
    void importRejectsOversizedAndInvalidSchemaVersionPayloads() {
        byte[] oversized = new byte[StyleLibraryTransferService.MAX_IMPORT_BYTES + 1];
        assertThatThrownBy(() -> transferService.importBundle(oversized, true, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum allowed size");

        byte[] wrongVersion = "{\"schema_version\":2,\"style_profile\":{\"slug\":\"x\",\"name\":\"X\",\"curated\":{\"pragmatic_notes\":[],\"excerpts\":[]}}}"
                .getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> transferService.importBundle(wrongVersion, true, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("schema_version");

        byte[] stringVersion = "{\"schema_version\":\"1\",\"style_profile\":{\"slug\":\"x\",\"name\":\"X\",\"curated\":{\"pragmatic_notes\":[],\"excerpts\":[]}}}"
                .getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> transferService.importBundle(stringVersion, true, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("schema_version");
    }
}
