package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.runner.OwnerProfileService.OwnerProfileMutationResult;
import com.impatient0.envoy.runner.OwnerProfileService.OwnerProfileSnapshot;
import com.impatient0.envoy.state.ConfigOverride;
import com.impatient0.envoy.state.ConfigOverrideKey;
import com.impatient0.envoy.state.ConfigOverrideRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OwnerProfileServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesV13ConfigOverridesEnforcesKeyAllowlistAndResolvesLiveOwnerProfile() throws Exception {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("v13-owner-profile.db");
        StateConfiguration stateConfig = new StateConfiguration();
        DataSource dataSource = stateConfig.dataSource(jdbcUrl, 2, "v13-migration-test");
        Path baselineFile = tempDir.resolve("owner-profile.md");
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-14T00:00:00Z"));
        Clock clock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return nowRef.get();
            }
        };

        try {
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                Set<String> cols = new LinkedHashSet<>();
                try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(config_overrides)")) {
                    while (rs.next()) {
                        cols.add(rs.getString("name"));
                    }
                }
                assertThat(cols).containsExactlyInAnyOrder(
                        "config_key", "value_text", "updated_at", "updated_by");
            }

            assertThat(ConfigOverrideKey.fromDbKey("owner_profile")).isEqualTo(ConfigOverrideKey.OWNER_PROFILE);
            assertThatThrownBy(() -> ConfigOverrideKey.fromDbKey("secret_token"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Unsupported config_key");
            assertThatThrownBy(() -> ConfigOverrideKey.fromDbKey(" "))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ConfigOverride("unknown_key", "x", nowRef.get(), "admin"))
                    .isInstanceOf(IllegalArgumentException.class);

            Jdbi jdbi = stateConfig.jdbi(dataSource);
            ConfigOverrideRepository repo = new RunnerConfiguration().configOverrideRepository(jdbi);
            RunnerProperties runnerProps = new RunnerProperties();
            runnerProps.setOwnerProfilePath(baselineFile.toString());
            CacheSessionStore sessionStore = new CacheSessionStore();
            OwnerProfileService service = new OwnerProfileService(repo, runnerProps, sessionStore, clock);

            // 1. Missing file -> source = "empty"
            OwnerProfileSnapshot missing = service.inspect();
            assertThat(missing.baselineExists()).isFalse();
            assertThat(missing.baselineContent()).isEmpty();
            assertThat(missing.effectiveContent()).isEmpty();
            assertThat(missing.overridden()).isFalse();
            assertThat(missing.source()).isEqualTo("empty");
            assertThat(missing.updatedAt()).isNull();
            assertThat(missing.updatedBy()).isNull();
            assertThat(missing.estimatedTokens()).isZero();

            // 2. Host file created -> source = "file", picked up live without restart
            Files.writeString(baselineFile, "  Host Name: Ivan\nNever commit to loans.\n", StandardCharsets.UTF_8);
            OwnerProfileSnapshot fromFile = service.inspect();
            assertThat(fromFile.baselineExists()).isTrue();
            assertThat(fromFile.baselineContent()).isEqualTo("Host Name: Ivan\nNever commit to loans.");
            assertThat(fromFile.effectiveContent()).isEqualTo("Host Name: Ivan\nNever commit to loans.");
            assertThat(fromFile.overridden()).isFalse();
            assertThat(fromFile.source()).isEqualTo("file");
            assertThat(fromFile.estimatedTokens())
                    .isEqualTo(TokenEstimator.estimateTokens("Host Name: Ivan\nNever commit to loans."));

            // 3. Host file edited with updated mtime/size -> mtime+size cache invalidates cleanly
            Files.writeString(baselineFile, "Host Name: Ivan\nUpdated host rule.", StandardCharsets.UTF_8);
            Files.setLastModifiedTime(baselineFile, FileTime.from(Instant.parse("2026-12-14T00:05:00Z")));
            assertThat(service.resolveEffective())
                    .isEqualTo(new PromptResourceLoader.ResolvedOwnerProfile(
                            "Host Name: Ivan\nUpdated host rule.", "file"));

            // 4. Add two active CacheSessions, save SQLite override with evict=false -> sessions preserved
            CacheSession.SessionFingerprint fp = new CacheSession.SessionFingerprint(
                    "friend", PolicyMode.AUTONOMOUS.yamlValue(), "model", "personal",
                    CacheTtl.FIVE_MINUTES.yamlValue(), "curator", List.of(), List.of());
            sessionStore.put(RunnerFixtures.cacheSession(
                    101L, "s-1", "tg-1", fp, null, "b1", "b2", 1L, 1L, 10L, Map.of(), List.of(), nowRef.get()));
            sessionStore.put(RunnerFixtures.cacheSession(
                    102L, "s-2", "tg-2", fp, null, "b1", "b2", 1L, 1L, 10L, Map.of(), List.of(), nowRef.get()));

            OwnerProfileMutationResult saved = service.saveOverride("  SQLite override text  ", false, "admin");
            assertThat(saved.effectiveContent()).isEqualTo("SQLite override text");
            assertThat(saved.baselineContent()).isEqualTo("Host Name: Ivan\nUpdated host rule.");
            assertThat(saved.baselineExists()).isTrue();
            assertThat(saved.overridden()).isTrue();
            assertThat(saved.source()).isEqualTo("sqlite");
            assertThat(saved.updatedAt()).isEqualTo(nowRef.get());
            assertThat(saved.updatedBy()).isEqualTo("admin");
            assertThat(saved.evictedSessions()).isZero();
            assertThat(saved.activeCacheSessions()).isEqualTo(2);
            // Read-only disk baseline was never touched
            assertThat(Files.readString(baselineFile, StandardCharsets.UTF_8))
                    .isEqualTo("Host Name: Ivan\nUpdated host rule.");

            // 5. Empty string "" SQLite override intentionally suppresses disk baseline
            nowRef.set(Instant.parse("2026-12-14T00:10:00Z"));
            OwnerProfileMutationResult suppressed = service.saveOverride("", false, "admin");
            assertThat(suppressed.effectiveContent()).isEmpty();
            assertThat(suppressed.baselineContent()).isEqualTo("Host Name: Ivan\nUpdated host rule.");
            assertThat(suppressed.overridden()).isTrue();
            assertThat(suppressed.source()).isEqualTo("sqlite");
            assertThat(suppressed.estimatedTokens()).isZero();
            assertThat(service.resolveEffective())
                    .isEqualTo(new PromptResourceLoader.ResolvedOwnerProfile("", "sqlite"));

            // 6. Save with evict_active_sessions=true evicts all active sessions
            nowRef.set(Instant.parse("2026-12-14T00:15:00Z"));
            OwnerProfileMutationResult evictedSave = service.saveOverride("Urgent boundary", true, "admin");
            assertThat(evictedSave.evictedSessions()).isEqualTo(2);
            assertThat(evictedSave.activeCacheSessions()).isZero();
            assertThat(sessionStore.activeCount()).isZero();

            // 7. Reset deletes SQLite row and restores disk baseline cleanly (and is idempotent)
            sessionStore.put(RunnerFixtures.cacheSession(
                    103L, "s-3", "tg-3", fp, null, "b1", "b2", 1L, 1L, 10L, Map.of(), List.of(), nowRef.get()));
            OwnerProfileMutationResult reset = service.resetOverride(false);
            assertThat(reset.overridden()).isFalse();
            assertThat(reset.source()).isEqualTo("file");
            assertThat(reset.effectiveContent()).isEqualTo("Host Name: Ivan\nUpdated host rule.");
            assertThat(reset.updatedAt()).isNull();
            assertThat(reset.updatedBy()).isNull();
            assertThat(reset.evictedSessions()).isZero();
            assertThat(reset.activeCacheSessions()).isEqualTo(1);

            OwnerProfileMutationResult idempotentReset = service.resetOverride(true);
            assertThat(idempotentReset.overridden()).isFalse();
            assertThat(idempotentReset.evictedSessions()).isEqualTo(1);
            assertThat(idempotentReset.activeCacheSessions()).isZero();
        } finally {
            if (dataSource instanceof HikariDataSource hikari) {
                hikari.close();
            }
        }
    }
}
