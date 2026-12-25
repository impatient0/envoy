package com.impatient0.envoy.state;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class ContactSettingsServiceIntegrationTest {

    @TempDir
    Path tempDir;

    private DataSource dataSource;
    private Jdbi jdbi;
    private ChatSettingsRepository repository;
    private PolicyOverrideRepository overrideRepository;
    private PolicyLoader policyLoader;
    private PolicyCatalog catalog;
    private MutableClock clock;
    private ContactSettingsService service;

    @BeforeEach
    void setUp() {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("contact-settings.db");
        StateConfiguration stateConfig = new StateConfiguration();
        dataSource = stateConfig.dataSource(jdbcUrl, 2, "contact-settings-test");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        jdbi = stateConfig.jdbi(dataSource);
        repository = stateConfig.chatSettingsRepository(jdbi);
        overrideRepository = stateConfig.policyOverrideRepository(jdbi);
        policyLoader = new PolicyLoader();
        catalog = policyLoader.load(Path.of("config/policies.yaml"));
        clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));
        JsonMapper jsonMapper = JsonMapper.builder().build();
        CompositePolicyCatalogProvider catalogProvider = new CompositePolicyCatalogProvider(
                PolicyCatalogProvider.staticCatalog(catalog),
                overrideRepository,
                stateConfig.styleLibraryRepository(jdbi),
                policyLoader,
                jsonMapper,
                clock);
        PolicyOverrideService overrideService = new PolicyOverrideService(
                catalogProvider, overrideRepository, policyLoader, jdbi, jsonMapper, clock);
        service = StateWebhookFixtures.contactSettingsService(
                repository,
                new PolicyResolver(catalogProvider),
                overrideService,
                jdbi,
                jsonMapper,
                clock);
    }

    @AfterEach
    void tearDown() {
        if (dataSource instanceof HikariDataSource hikari) {
            hikari.close();
        }
    }

    @Test
    void absentChatDefaultsCleanlyAndResolvesFailClosedUntaggedPolicy() {
        assertThat(service.findByChatId(101L)).isEmpty();
        ContactSettings defaults = service.getOrDefault(101L);
        assertThat(defaults.chatId()).isEqualTo(101L);
        assertThat(defaults.configured()).isFalse();
        assertThat(defaults.tags()).isEmpty();
        assertThat(service.activeModeOverride(101L)).isNull();
        assertThat(defaults.externalPeerId()).isNull();
        assertThat(defaults.autonomyPaused()).isFalse();
        assertThat(defaults.autonomyPausedReason()).isNull();
        assertThat(defaults.pausedAt()).isNull();
        assertThat(service.listAll()).isEmpty();

        ResolvedPolicy resolved = service.resolvePolicy(101L);
        assertThat(resolved.primaryTag()).isEqualTo("untagged");
        assertThat(resolved.mode()).isEqualTo(PolicyMode.IGNORE);
    }

    @Test
    void updateSettingsNormalizesTagsAppliesModeOverrideAndPreservesPauseState() {
        ContactSettings created = service.updateSettings(
                201L,
                Arrays.asList("  friend ", "", null, "shadow", "friend", "  vip  "),
                PolicyMode.OBSERVE_ONLY,
                false,
                "  alice_honcho  ",
                false, "test");

        assertThat(created.configured()).isTrue();
        assertThat(created.tags()).containsExactly("friend", "shadow", "vip");
        assertThat(service.activeModeOverride(201L)).isEqualTo(PolicyMode.OBSERVE_ONLY);
        assertThat(created.externalPeerId()).isEqualTo("alice_honcho");
        assertThat(created.autonomyPaused()).isFalse();
        assertThat(service.resolvePolicy(201L).mode()).isEqualTo(PolicyMode.OBSERVE_ONLY);
        assertThat(overrideRepository.findOne("chat", "201", "mode").orElseThrow().valueJson())
                .isEqualTo("\"observe_only\"");

        // Pausing preserves tags, mode override in policy_overrides, externalPeerId.
        clock.advance(Duration.ofMinutes(5));
        ContactSettings paused = service.pauseChat(201L, "  financial_commitment  ");
        assertThat(paused.autonomyPaused()).isTrue();
        assertThat(paused.autonomyPausedReason()).isEqualTo("financial_commitment");
        assertThat(paused.pausedAt()).isEqualTo(clock.instant());
        assertThat(paused.tags()).containsExactly("friend", "shadow", "vip");
        assertThat(service.activeModeOverride(201L)).isEqualTo(PolicyMode.OBSERVE_ONLY);
        assertThat(paused.externalPeerId()).isEqualTo("alice_honcho");

        // Clearing modeOverride & externalPeerId while keeping tags & pause state.
        clock.advance(Duration.ofMinutes(5));
        ContactSettings updated = service.updateSettings(
                201L,
                null,
                null,
                true,
                null,
                true, "test");
        assertThat(updated.tags()).containsExactly("friend", "shadow", "vip");
        assertThat(service.activeModeOverride(201L)).isNull();
        assertThat(overrideRepository.findOne("chat", "201", "mode")).isEmpty();
        assertThat(updated.externalPeerId()).isNull();
        assertThat(updated.autonomyPaused()).isTrue();
        assertThat(updated.autonomyPausedReason()).isEqualTo("financial_commitment");
        assertThat(service.resolvePolicy(201L).mode()).isEqualTo(PolicyMode.SHADOW_DRAFT);
        assertThat(service.listAll()).hasSize(1);
    }

    @Test
    void updateSettingsRejectsConflictsBlankExternalPeerIdAndNonRunnableModelWithoutPersisting() {
        // Conflicting mode_override + clear_mode_override
        assertThatThrownBy(() -> service.updateSettings(
                        301L, List.of("friend"), PolicyMode.AUTONOMOUS, true, null, false, "test"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("clear_mode_override");
        assertThat(service.findByChatId(301L)).isEmpty();

        // Conflicting external_peer_id + clear_external_peer_id
        assertThatThrownBy(() -> service.updateSettings(
                        301L, List.of("friend"), null, false, "peer_1", true, "test"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("clear_external_peer_id");
        assertThat(service.findByChatId(301L)).isEmpty();

        // Blank external_peer_id rejected
        assertThatThrownBy(() -> service.updateSettings(
                        301L, List.of("friend"), null, false, "   ", false, "test"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("external_peer_id");
        assertThat(service.findByChatId(301L)).isEmpty();

        // Setting mode_override to SHADOW_DRAFT or AUTONOMOUS on untagged/model=none rejected without persisting
        assertThatThrownBy(() -> service.updateSettings(
                        302L, List.of(), PolicyMode.SHADOW_DRAFT, false, null, false, "test"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no runnable model");
        assertThat(service.findByChatId(302L)).isEmpty();

        assertThatThrownBy(() -> service.updateSettings(
                        303L, List.of("shadow"), PolicyMode.AUTONOMOUS, false, null, false, "test"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no runnable model");
        assertThat(service.findByChatId(303L)).isEmpty();

        // Even if a chat already has ["friend"] + mode_override=AUTONOMOUS, clearing tags to [] rejects without mutating
        service.updateSettings(304L, List.of("friend"), PolicyMode.AUTONOMOUS, false, null, false, "test");
        assertThatThrownBy(() -> service.updateSettings(
                        304L, List.of(), null, false, null, false, "test"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no runnable model");
        assertThat(service.findByChatId(304L).orElseThrow().tags()).containsExactly("friend");

        // Rejects custom catalog profile with uppercase/mixed-case "NONE" model in OBSERVE_ONLY promoted via mode_override
        PolicyCatalog customCatalog = new PolicyLoader().loadYaml(PolicyFixtures.baselineDefaultsYaml() + """
                toolpacks:
                  none: { tools: [] }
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
                  observer:
                    priority: 10
                    mode: observe_only
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: NoNe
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
                """);
        JsonMapper customMapper = JsonMapper.builder().build();
        CompositePolicyCatalogProvider customProvider = new CompositePolicyCatalogProvider(
                PolicyCatalogProvider.staticCatalog(customCatalog),
                overrideRepository,
                new StateConfiguration().styleLibraryRepository(jdbi),
                policyLoader,
                customMapper,
                clock);
        PolicyOverrideService customOverrideService = new PolicyOverrideService(
                customProvider, overrideRepository, policyLoader, jdbi, customMapper, clock);
        ContactSettingsService customService = StateWebhookFixtures.contactSettingsService(
                repository, new PolicyResolver(customProvider), customOverrideService, jdbi, customMapper, clock);
        assertThatThrownBy(() -> customService.updateSettings(
                        305L, List.of("observer"), PolicyMode.SHADOW_DRAFT, false, null, false, "test"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no runnable model");
        assertThat(customService.findByChatId(305L)).isEmpty();
        assertThat(overrideRepository.findOne("chat", "305", "mode")).isEmpty();
    }

    @Test
    void pauseResumeAndReconcileHumanMessageEnforceTimestampOrderingAndIdempotency() throws Exception {
        assertThatThrownBy(() -> service.pauseChat(0L, "reason"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.pauseChat(401L, "   "))
                .isInstanceOf(IllegalArgumentException.class);

        // Resume on absent chat is idempotent and does not insert a row.
        ContactSettings absentResume = service.resumeChat(401L);
        assertThat(absentResume.configured()).isFalse();
        assertThat(absentResume.autonomyPaused()).isFalse();
        assertThat(service.findByChatId(401L)).isEmpty();
        assertThat(service.reconcileHumanMessage(401L, clock.instant())).isFalse();

        // Pause a chat.
        Instant pausedAt = clock.instant();
        ContactSettings paused = service.pauseChat(401L, "large_video");
        assertThat(paused.autonomyPaused()).isTrue();
        assertThat(paused.pausedAt()).isEqualTo(pausedAt);

        // Null, before, and equal timestamps do NOT clear the pause latch.
        assertThat(service.reconcileHumanMessage(401L, null)).isFalse();
        assertThat(service.reconcileHumanMessage(401L, pausedAt.minusSeconds(10))).isFalse();
        assertThat(service.reconcileHumanMessage(401L, pausedAt)).isFalse();
        assertThat(service.getOrDefault(401L).autonomyPaused()).isTrue();

        // Strictly later human message clears the pause latch.
        clock.advance(Duration.ofSeconds(30));
        assertThat(service.reconcileHumanMessage(401L, pausedAt.plusSeconds(1))).isTrue();
        ContactSettings unpaused = service.findByChatId(401L).orElseThrow();
        assertThat(unpaused.autonomyPaused()).isFalse();
        assertThat(unpaused.autonomyPausedReason()).isNull();
        assertThat(unpaused.pausedAt()).isNull();

        // Reconciling again while already unpaused returns false.
        assertThat(service.reconcileHumanMessage(401L, pausedAt.plusSeconds(60))).isFalse();

        // Idempotent resume on unpaused row.
        assertThat(service.resumeChat(401L).autonomyPaused()).isFalse();

        // Legacy/corrupt paused row with paused_at = NULL still clears on non-null humanMessageAt.
        try (Connection conn = dataSource.getConnection();
                Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    INSERT INTO chat_settings (
                        chat_id, tags_json, autonomy_paused, autonomy_paused_reason, paused_at, created_at, updated_at
                    ) VALUES (
                        402, '["friend"]', 1, 'legacy_pause', NULL, '2026-12-01T10:00:00Z', '2026-12-01T10:00:00Z'
                    )
                    """);
        }
        assertThat(service.reconcileHumanMessage(402L, pausedAt)).isTrue();
        assertThat(service.findByChatId(402L).orElseThrow().autonomyPaused()).isFalse();
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration duration) {
            current.updateAndGet(i -> i.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
