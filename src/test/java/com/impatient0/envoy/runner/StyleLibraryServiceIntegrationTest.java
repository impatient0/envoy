package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.StyleLibraryService.DeleteResult;
import com.impatient0.envoy.runner.StyleLibraryService.SaveRequest;
import com.impatient0.envoy.runner.StyleLibraryService.ScopeReference;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryConflictException;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryDetail;
import com.impatient0.envoy.runner.StyleLibraryService.StyleLibraryNotFoundException;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import com.impatient0.envoy.state.PolicyOverride;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StickerVisualEntry;
import com.impatient0.envoy.state.StyleLibraryRepository;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.StringNode;

class StyleLibraryServiceIntegrationTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-13T10:00:00Z");

    @TempDir
    Path tempDir;

    private DataSource dataSource;
    private Jdbi jdbi;
    private PolicyLoader policyLoader;
    private PolicyOverrideRepository overrideRepo;
    private ChatSettingsRepository chatSettingsRepo;
    private StickerVisualCacheRepository visualCacheRepo;
    private StyleLibraryRepository styleLibraryRepo;
    private CacheSessionStore sessionStore;
    private CompositePolicyCatalogProvider catalogProvider;
    private PolicyOverrideService overrideService;
    private StyleLibraryService service;
    private Clock clock;

    @BeforeEach
    void setUp() {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("style-library-service.db");
        StateConfiguration stateConfig = new StateConfiguration();
        dataSource = stateConfig.dataSource(jdbcUrl, 4, "style-library-svc-test");
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbi = stateConfig.jdbi(dataSource);
        policyLoader = new PolicyLoader();
        overrideRepo = stateConfig.policyOverrideRepository(jdbi);
        chatSettingsRepo = stateConfig.chatSettingsRepository(jdbi);
        visualCacheRepo = stateConfig.stickerVisualCacheRepository(jdbi);
        styleLibraryRepo = stateConfig.styleLibraryRepository(jdbi);
        sessionStore = new CacheSessionStore();
        clock = Clock.fixed(T0, ZoneOffset.UTC);

        PolicyCatalog baseline = policyLoader.load(Path.of("config/policies.yaml"));
        catalogProvider = new CompositePolicyCatalogProvider(
                PolicyCatalogProvider.staticCatalog(baseline),
                overrideRepo,
                styleLibraryRepo,
                policyLoader,
                JSON_MAPPER,
                clock);
        overrideService = new PolicyOverrideService(
                catalogProvider, overrideRepo, policyLoader, jdbi, JSON_MAPPER, clock);
        service = new StyleLibraryService(
                styleLibraryRepo,
                catalogProvider,
                overrideRepo,
                chatSettingsRepo,
                visualCacheRepo,
                sessionStore,
                jdbi,
                JSON_MAPPER,
                clock);
    }

    @AfterEach
    void tearDown() {
        if (dataSource instanceof HikariDataSource hikari) {
            hikari.close();
        }
    }

    @Test
    void validatesInputsSupportsEmptyExcerptsPreservesDisabledFlagsAndResolvesForBlock2() {
        CuratedStyleProfile emptyExcerpts = new CuratedStyleProfile(
                List.of("Concise professional tone"), List.of(), List.of("👍"), List.of("🔥"));
        CuratedPragmaticsProfile pragmatics = new CuratedPragmaticsProfile(
                List.of(
                        new CuratedStickerEntry("stk_ok", "pack", "😄", false, 3, "happy", "warm", false),
                        new CuratedStickerEntry("stk_off", "pack", "🙈", false, 2, "shy", "playful", true)),
                List.of(
                        new CuratedEmojiEntry("👍", 5, "Quick confirmation", false),
                        new CuratedEmojiEntry("💀", 2, "Disabled irony", true)),
                List.of(
                        new CuratedReactionEntry("🔥", 4, "Hype", false),
                        new CuratedReactionEntry("🤡", 1, "Disabled tease", true)));

        visualCacheRepo.upsert(new StickerVisualEntry(
                "stk_ok", "pack", "😄", false, "Smiling sun sticker", "vision-model", T0, T0));

        StyleLibraryDetail created = service.create(
                "client-concise_1",
                new SaveRequest(
                        "Client Concise",
                        "Hand-authored client template",
                        emptyExcerpts,
                        null,
                        pragmatics,
                        JSON_MAPPER.createObjectNode().put("sample_size_turns", 18),
                        "manual"));

        assertThat(created.slug()).isEqualTo("client-concise_1");
        assertThat(created.curated().excerpts()).isEmpty();
        assertThat(created.pragmatics().stickers()).hasSize(2);
        assertThat(created.pragmatics().stickers().get(1).disabled()).isTrue();
        assertThat(created.pragmatics().emojis().get(1).disabled()).isTrue();
        assertThat(created.pragmatics().reactions().get(1).disabled()).isTrue();

        ResolvedStyleProfile resolvedStyle = service.resolveStyleForBlock2("client-concise_1").orElseThrow();
        assertThat(resolvedStyle.isLibraryTemplate()).isTrue();
        assertThat(resolvedStyle.librarySlug()).isEqualTo("client-concise_1");
        assertThat(resolvedStyle.libraryName()).isEqualTo("Client Concise");
        assertThat(resolvedStyle.sampleSizeTurns()).isEqualTo(18);
        assertThat(resolvedStyle.excerpts()).isEmpty();

        ResolvedPragmaticsProfile resolvedPragmatics = service.resolvePragmaticsForBlock2(
                "client-concise_1", catalogProvider.current().defaults().styleCurator()).orElseThrow();
        assertThat(resolvedPragmatics.isLibraryTemplate()).isTrue();
        assertThat(resolvedPragmatics.stickers()).extracting(ResolvedPragmaticsProfile.ResolvedSticker::stickerId)
                .containsExactly("stk_ok");
        assertThat(resolvedPragmatics.stickers().getFirst().visualSummary()).isEqualTo("Smiling sun sticker");
        assertThat(resolvedPragmatics.emojis()).extracting(CuratedEmojiEntry::emoji).containsExactly("👍");
        assertThat(resolvedPragmatics.reactions()).extracting(CuratedReactionEntry::emoji).containsExactly("🔥");

        // Reject invalid slug, blank name, duplicate slug, and invalid synthetic excerpt role.
        assertThatThrownBy(() -> service.create("Bad_Slug", new SaveRequest(
                "Name", "", emptyExcerpts, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("^[a-z0-9][a-z0-9_-]{0,63}$");
        assertThatThrownBy(() -> service.create("valid-slug", new SaveRequest(
                "  ", "", emptyExcerpts, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name");
        assertThatThrownBy(() -> service.create("client-concise_1", new SaveRequest(
                "Dup", "", emptyExcerpts, null, null, null, null)))
                .isInstanceOf(StyleLibraryConflictException.class);
        CuratedStyleProfile badExcerpt = new CuratedStyleProfile(
                List.of(),
                List.of(new CuratedStyleExcerpt(
                        "s1", "reply", null,
                        List.of(new StyleCandidateMessage(
                                1L, "daemon", 100L, "bad role", null, null, null, null, null, null, List.of())))),
                List.of(),
                List.of());
        assertThatThrownBy(() -> service.create("bad-role", new SaveRequest(
                "Bad Role", "", badExcerpt, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void createUnquarantinesPendingOverridesAndUpdateEvictsBoundSessionsImmediately() {
        // Pre-seed a quarantined policy_overrides row referencing library:future-voice.
        overrideRepo.upsert(new PolicyOverride(
                "primary_profile", "client", "style_profile", "\"library:future-voice\"", T0, "admin"));
        catalogProvider.recompose();
        assertThat(catalogProvider.quarantineWarnings())
                .extracting(w -> w.scopeType() + ":" + w.scopeKey() + ":" + w.fieldPath())
                .containsExactly("primary_profile:client:style_profile");
        PolicyResolver resolver = new PolicyResolver(catalogProvider);
        assertThat(resolver.resolve(201L, List.of("client")).styleProfile()).isEqualTo("curator");

        // Creating the library profile recomposes and automatically un-quarantines the override.
        CuratedStyleProfile curated = new CuratedStyleProfile(
                List.of("Direct and warm"),
                List.of(new CuratedStyleExcerpt(
                        "s1",
                        "reply",
                        null,
                        List.of(
                                McpFixtures.styleCandidateMessage(1L, "peer", 100L, "eta?", null, null, null, List.of()),
                                McpFixtures.styleCandidateMessage(2L, "owner", 110L, "tomorrow 10am!", 1L, null, null, List.of())))),
                List.of(),
                List.of());
        service.create("future-voice", new SaveRequest(
                "Future Voice", "", curated, new StyleMetrics(1.2, 18, 0.2, 0.8, 0.0, 0.0, 0.0), null, null, null));

        assertThat(catalogProvider.quarantineWarnings()).isEmpty();
        assertThat(resolver.resolve(201L, List.of("client")).styleProfile()).isEqualTo("library:future-voice");

        // Put two active CacheSessions: 201 bound to library:future-voice, 202 bound to curator.
        var clientPolicy = resolver.resolve(201L, List.of("client"));
        var friendPolicy = resolver.resolve(202L, List.of("friend"));
        sessionStore.put(RunnerFixtures.cacheSession(
                201L, "s-201", "tg-201",
                CacheSession.SessionFingerprint.of(clientPolicy, List.of()),
                null, "b1", "b2", 1L, 1L, 100L, Map.of(), List.of(), T0));
        sessionStore.put(RunnerFixtures.cacheSession(
                202L, "s-202", "tg-202",
                CacheSession.SessionFingerprint.of(friendPolicy, List.of()),
                null, "b1", "b2", 1L, 1L, 100L, Map.of(), List.of(), T0));

        // Updating future-voice evicts 201 immediately while leaving 202 warm.
        service.update("future-voice", new SaveRequest(
                "Future Voice Updated", "edited", curated, null, null, null, null));
        assertThat(sessionStore.peek(201L)).isEmpty();
        assertThat(sessionStore.peek(202L)).isPresent();
    }

    @Test
    void deleteGuardsReferencesAcrossSqliteAndYamlAndForceClearsSqliteOnly() {
        // Build a custom catalog whose baseline YAML references library:yaml-bound on modifier vip.
        String customYaml = PolicyFixtures.baselineDefaultsYaml()
                + """
                toolpacks:
                  none: { tools: [] }
                  personal: { tools: [read_chat, send_message] }
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: none
                    reasoning_effort: none
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  friend:
                    priority: 20
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: personal
                    model: openai/gpt-test
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 10s, max_delay: 30s, urgency_multiplier: 0.5 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                modifiers:
                  vip:
                    priority: 10
                    style_profile: library:shared-voice
                chat_overrides: {}
                """;
        PolicyCatalog customCatalog = policyLoader.loadYaml(customYaml);
        CompositePolicyCatalogProvider customComposite = new CompositePolicyCatalogProvider(
                PolicyCatalogProvider.staticCatalog(customCatalog),
                overrideRepo,
                styleLibraryRepo,
                policyLoader,
                JSON_MAPPER,
                clock);
        PolicyOverrideService customOverrideSvc = new PolicyOverrideService(
                customComposite, overrideRepo, policyLoader, jdbi, JSON_MAPPER, clock);
        StyleLibraryService customLibSvc = new StyleLibraryService(
                styleLibraryRepo,
                customComposite,
                overrideRepo,
                chatSettingsRepo,
                visualCacheRepo,
                sessionStore,
                jdbi,
                JSON_MAPPER,
                clock);

        CuratedStyleProfile curated = new CuratedStyleProfile(List.of("warm"), List.of(), List.of(), List.of());
        customLibSvc.create("shared-voice", new SaveRequest(
                "Shared Voice", "", curated, null, null, null, null));

        // Add SQLite overrides on chat 901 and primary_profile friend.
        customOverrideSvc.patchScope(
                ScopeType.CHAT, "901", Map.of("style_profile", StringNode.valueOf("library:shared-voice")), "admin");
        customOverrideSvc.patchScope(
                ScopeType.PRIMARY_PROFILE, "friend", Map.of("style_profile", StringNode.valueOf("library:shared-voice")), "admin");

        // Bind an active CacheSession on chat 901.
        PolicyResolver resolver = new PolicyResolver(customComposite);
        ResolvedPolicy chat901 = resolver.resolve(901L, List.of("friend"));
        assertThat(chat901.styleProfile()).isEqualTo("library:shared-voice");
        sessionStore.put(RunnerFixtures.cacheSession(
                901L, "s-901", "tg-901",
                CacheSession.SessionFingerprint.of(chat901, List.of()),
                null, "b1", "b2", 1L, 1L, 100L, Map.of(), List.of(), T0));

        // Non-force delete fails with StyleLibraryConflictException listing all 3 scopes.
        assertThatThrownBy(() -> customLibSvc.delete("shared-voice", false))
                .isInstanceOf(StyleLibraryConflictException.class)
                .satisfies(ex -> {
                    StyleLibraryConflictException conflict = (StyleLibraryConflictException) ex;
                    assertThat(conflict.referencingScopes())
                            .extracting(r -> r.scopeLabel() + "@" + r.source())
                            .containsExactlyInAnyOrder(
                                    "primary_profile:friend@sqlite_override",
                                    "chat:901@sqlite_override",
                                    "modifier:vip@policies_yaml");
                });
        assertThat(styleLibraryRepo.existsBySlug("shared-voice")).isTrue();

        // Force delete removes the library row, clears SQLite overrides, evicts session 901,
        // and quarantines the remaining baseline YAML modifier:vip reference.
        DeleteResult result = customLibSvc.delete("shared-voice", true);
        assertThat(result.clearedOverrideCount()).isEqualTo(2);
        assertThat(result.remainingYamlReferences())
                .extracting(ScopeReference::scopeLabel)
                .containsExactly("modifier:vip");
        assertThat(styleLibraryRepo.existsBySlug("shared-voice")).isFalse();
        assertThat(overrideRepo.findOne("chat", "901", "style_profile")).isEmpty();
        assertThat(overrideRepo.findOne("primary_profile", "friend", "style_profile")).isEmpty();
        assertThat(sessionStore.peek(901L)).isEmpty();
        assertThat(customComposite.quarantineWarnings())
                .extracting(w -> w.scopeType() + ":" + w.scopeKey() + ":" + w.fieldPath())
                .containsExactly("modifier:vip:style_profile");
        assertThat(resolver.resolve(901L, List.of("friend", "vip")).styleProfile()).isEqualTo("curator");

        assertThatThrownBy(() -> customLibSvc.delete("missing", false))
                .isInstanceOf(StyleLibraryNotFoundException.class);
    }

    @Test
    void cloneDuplicatesPayloadAndEnforces404And409AndUnquarantinesPendingOverride() {
        CuratedStyleProfile curated = new CuratedStyleProfile(
                List.of("Warm and concise"), List.of(), List.of("👍"), List.of("🔥"));
        StyleMetrics metrics = new StyleMetrics(1.4, 19.0, 0.3, 0.5, 0.1, 0.0, 0.1);
        CuratedPragmaticsProfile pragmatics = new CuratedPragmaticsProfile(
                List.of(),
                List.of(new CuratedEmojiEntry("👍", 4, "Ack", false)),
                List.of(new CuratedReactionEntry("🔥", 2, "Hype", false)));

        service.create("base-voice", new SaveRequest(
                "Base Voice",
                "Original template",
                curated,
                metrics,
                pragmatics,
                JSON_MAPPER.createObjectNode().put("source_chat_count", 2),
                "openai/gpt-curator"));

        overrideRepo.upsert(new PolicyOverride(
                "primary_profile", "colleague", "style_profile", "\"library:cloned-voice\"", T0, "admin"));
        catalogProvider.recompose();
        assertThat(catalogProvider.quarantineWarnings()).hasSize(1);

        StyleLibraryDetail cloned = service.cloneProfile("base-voice", "cloned-voice", "Cloned Voice");
        assertThat(cloned.slug()).isEqualTo("cloned-voice");
        assertThat(cloned.name()).isEqualTo("Cloned Voice");
        assertThat(cloned.description()).isEqualTo("Original template");
        assertThat(cloned.curated()).isEqualTo(curated);
        assertThat(cloned.metrics()).isEqualTo(metrics);
        assertThat(cloned.pragmatics()).isEqualTo(pragmatics);
        assertThat(cloned.curatedModel()).isEqualTo("openai/gpt-curator");
        assertThat(catalogProvider.quarantineWarnings()).isEmpty();

        assertThatThrownBy(() -> service.cloneProfile("missing-src", "new-slug", "New"))
                .isInstanceOf(StyleLibraryNotFoundException.class);
        assertThatThrownBy(() -> service.cloneProfile("base-voice", "cloned-voice", "Dup"))
                .isInstanceOf(StyleLibraryConflictException.class);
    }
}
