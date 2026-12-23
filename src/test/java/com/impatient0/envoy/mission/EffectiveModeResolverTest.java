package com.impatient0.envoy.mission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EffectiveModeResolverTest {

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private DirectiveRepository directiveRepo;
    private MutableClock clock;
    private EffectiveModeResolver resolver;

    @BeforeEach
    void setUp() {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("effective-mode.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        directiveRepo = stateConfig.directiveRepository(jdbi);
        clock = new MutableClock(Instant.parse("2026-12-23T10:00:00Z"));
        resolver = new EffectiveModeResolver(directiveRepo, clock, Duration.ofMinutes(30));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void enforcesReadTimeExpiryEarliestDeadlinePausedAndIgnorePrecedence() {
        Instant t0 = clock.instant();
        directiveRepo.insert(new Directive(
                "d-late", null, 101L, "Alice", "late", "done", false, "active",
                null, null, null, false, true, t0.plusSeconds(600), t0, t0, null));
        directiveRepo.insert(new Directive(
                "d-early", null, 101L, "Alice", "early", "done", false, "active",
                null, null, null, false, true, t0.plusSeconds(120), t0, t0, null));

        EffectiveModeResolver.Resolution active = resolver.resolve(101L, PolicyMode.OBSERVE_ONLY, false);
        assertThat(active.baseMode()).isEqualTo(PolicyMode.OBSERVE_ONLY);
        assertThat(active.effectiveMode()).isEqualTo(PolicyMode.AUTONOMOUS);
        assertThat(active.temporaryAutonomyActive()).isTrue();
        assertThat(active.temporaryAutonomyDeadlineAt()).isEqualTo(t0.plusSeconds(120));
        assertThat(active.posture()).isEqualTo(EffectiveModeResolver.ExecutionPosture.TEMPORARY_AUTONOMY);

        // autonomy_paused supersedes temporary_autonomy
        EffectiveModeResolver.Resolution paused = resolver.resolve(101L, PolicyMode.OBSERVE_ONLY, true);
        assertThat(paused.effectiveMode()).isEqualTo(PolicyMode.OBSERVE_ONLY);
        assertThat(paused.temporaryAutonomyActive()).isFalse();
        assertThat(paused.posture()).isEqualTo(EffectiveModeResolver.ExecutionPosture.BASE);

        // base PolicyMode.IGNORE supersedes temporary_autonomy
        EffectiveModeResolver.Resolution ignored = resolver.resolve(101L, PolicyMode.IGNORE, false);
        assertThat(ignored.effectiveMode()).isEqualTo(PolicyMode.IGNORE);
        assertThat(ignored.temporaryAutonomyActive()).isFalse();
        assertThat(ignored.posture()).isEqualTo(EffectiveModeResolver.ExecutionPosture.BASE);

        // Read-time expiry drops d-early exactly at deadline_at, leaving d-late as earliest deadline
        clock.set(t0.plusSeconds(120));
        EffectiveModeResolver.Resolution afterFirstExpiry = resolver.resolve(101L, PolicyMode.OBSERVE_ONLY, false);
        assertThat(afterFirstExpiry.temporaryAutonomyActive()).isTrue();
        assertThat(afterFirstExpiry.temporaryAutonomyDeadlineAt()).isEqualTo(t0.plusSeconds(600));

        // Once all deadlines pass, immediately reverts without waiting for MissionDeadlineSweeper
        clock.set(t0.plusSeconds(600));
        EffectiveModeResolver.Resolution expired = resolver.resolve(101L, PolicyMode.OBSERVE_ONLY, false);
        assertThat(expired.effectiveMode()).isEqualTo(PolicyMode.OBSERVE_ONLY);
        assertThat(expired.temporaryAutonomyActive()).isFalse();
        assertThat(expired.posture()).isEqualTo(EffectiveModeResolver.ExecutionPosture.BASE);
    }

    @Test
    void tracksTailWatchOnlyOnObserveOnlyForEligibleResolvedStatusesAndStopsOnEscalationOrExpiry() {
        Instant t0 = clock.instant();
        // cancelled and no_response never enter tail watch
        directiveRepo.insert(new Directive(
                "d-cancel", null, 201L, "Bob", "cancelled", "done", false, "cancelled",
                "stopped", null, null, false, true, t0.plusSeconds(600), t0, t0, t0));
        assertThat(resolver.executionPosture(201L, PolicyMode.OBSERVE_ONLY, false))
                .isEqualTo(EffectiveModeResolver.ExecutionPosture.BASE);

        directiveRepo.insert(new Directive(
                "d-timeout", null, 202L, "Cara", "timeout", "done", false, "no_response",
                "expired", null, null, false, true, t0.plusSeconds(600), t0, t0, t0));
        assertThat(resolver.executionPosture(202L, PolicyMode.OBSERVE_ONLY, false))
                .isEqualTo(EffectiveModeResolver.ExecutionPosture.BASE);

        // confirmed on observe_only enters TAIL_WATCH with effectiveMode remaining OBSERVE_ONLY
        directiveRepo.insert(new Directive(
                "d-ok", null, 203L, "Dana", "confirmed", "done", false, "confirmed",
                "yes", 10L, "sure", false, true, t0.plusSeconds(600), t0, t0, t0));
        EffectiveModeResolver.Resolution watch = resolver.resolve(203L, PolicyMode.OBSERVE_ONLY, false);
        assertThat(watch.effectiveMode()).isEqualTo(PolicyMode.OBSERVE_ONLY);
        assertThat(watch.temporaryAutonomyActive()).isFalse();
        assertThat(watch.posture()).isEqualTo(EffectiveModeResolver.ExecutionPosture.TAIL_WATCH);
        assertThat(watch.tailWatchEndsAt()).isEqualTo(t0.plus(Duration.ofMinutes(30)));
        assertThat(watch.tailWatchLatestResolvedAt()).isEqualTo(t0);

        // shadow_draft never enters TAIL_WATCH
        assertThat(resolver.executionPosture(203L, PolicyMode.SHADOW_DRAFT, false))
                .isEqualTo(EffectiveModeResolver.ExecutionPosture.BASE);

        // Single tail-watch escalation ends the watch immediately without latching autonomy_paused
        clock.set(t0.plusSeconds(60));
        resolver.recordTailWatchEscalation(203L);
        assertThat(resolver.executionPosture(203L, PolicyMode.OBSERVE_ONLY, false))
                .isEqualTo(EffectiveModeResolver.ExecutionPosture.BASE);

        // A newer resolved directive opens a fresh tail watch window
        Instant t2 = t0.plusSeconds(120);
        clock.set(t2);
        directiveRepo.insert(new Directive(
                "d-ok-2", null, 203L, "Dana", "confirmed 2", "done", false, "needs_owner_input",
                "ambiguous", 11L, "maybe", false, true, t2.plusSeconds(600), t2, t2, t2));
        assertThat(resolver.executionPosture(203L, PolicyMode.OBSERVE_ONLY, false))
                .isEqualTo(EffectiveModeResolver.ExecutionPosture.TAIL_WATCH);

        // Ends exactly at resolved_at + tailWatchWindow
        clock.set(t2.plus(Duration.ofMinutes(30)));
        assertThat(resolver.executionPosture(203L, PolicyMode.OBSERVE_ONLY, false))
                .isEqualTo(EffectiveModeResolver.ExecutionPosture.BASE);

        // Duration.ZERO disables tail watch completely
        clock.set(t2.plusSeconds(1));
        EffectiveModeResolver disabled = new EffectiveModeResolver(directiveRepo, clock, Duration.ZERO);
        assertThat(disabled.executionPosture(203L, PolicyMode.OBSERVE_ONLY, false))
                .isEqualTo(EffectiveModeResolver.ExecutionPosture.BASE);

        assertThatThrownBy(() -> new EffectiveModeResolver(directiveRepo, clock, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void set(Instant next) {
            this.current = next;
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
            return current;
        }
    }
}
