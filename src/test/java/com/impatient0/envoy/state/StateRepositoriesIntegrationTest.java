package com.impatient0.envoy.state;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.statement.UnableToExecuteStatementException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

// Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
// WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StateRepositoriesIntegrationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void registerDatasource(DynamicPropertyRegistry registry) {
        Path dbFile = tempDir.resolve("state-repos.db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + dbFile.toAbsolutePath());
    }

    @Autowired
    private Jdbi jdbi;

    @Autowired
    private HonchoWatermarkRepository honchoWatermarks;

    @Autowired
    private MediaArtifactRepository mediaArtifacts;

    @Autowired
    private SurfacedAbortRepository surfacedAborts;

    @Autowired
    private ScheduledWakeRepository scheduledWakes;

    @Autowired
    private ShadowDraftRepository shadowDrafts;

    @Autowired
    private MissionRepository missions;

    @Autowired
    private DirectiveRepository directives;

    @Autowired
    private TurnTelemetryRepository turnTelemetry;

    @Autowired
    private ChatSettingsRepository chatSettings;

    @Autowired
    private PolicyOverrideRepository policyOverrides;

    @Autowired
    private AdminContactFavoriteRepository contactFavorites;

    @Test
    void flywayCreatesAllOperationalTables() {
        List<String> tables = jdbi.withHandle(handle -> handle.createQuery("""
                        SELECT name FROM sqlite_master
                        WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name != 'flyway_schema_history'
                        ORDER BY name
                        """)
                .mapTo(String.class)
                .list());

        assertThat(tables).containsExactly(
                "admin_contact_favorites",
                "chat_pragmatics_profiles",
                "chat_settings",
                "chat_style_profiles",
                "config_overrides",
                "directives",
                "honcho_watermarks",
                "llm_model_catalog_entries",
                "llm_model_catalog_providers",
                "media_artifacts",
                "missions",
                "policy_overrides",
                "scheduled_wakes",
                "shadow_drafts",
                "sticker_visual_cache",
                "style_library_profiles",
                "surfaced_aborts",
                "turn_telemetry");
    }

    @Test
    void adminContactFavoritesReplaceAllPreservesOrderAndClears() {
        Instant t1 = Instant.parse("2026-12-07T00:00:00Z");
        Instant t2 = Instant.parse("2026-12-07T00:05:00Z");

        assertThat(contactFavorites.findAllChatIdsOrdered()).isEmpty();

        contactFavorites.replaceAll(List.of(3003L, 1001L, 2002L), t1);
        assertThat(contactFavorites.findAllChatIdsOrdered()).containsExactly(3003L, 1001L, 2002L);

        contactFavorites.replaceAll(List.of(2002L, 3003L), t2);
        assertThat(contactFavorites.findAllChatIdsOrdered()).containsExactly(2002L, 3003L);

        contactFavorites.replaceAll(List.of(), t2);
        assertThat(contactFavorites.findAllChatIdsOrdered()).isEmpty();
    }

    @Test
    void honchoWatermarkUpsertAndRead() {
        Instant t1 = Instant.parse("2026-11-25T10:00:00Z");
        Instant t2 = Instant.parse("2026-11-25T10:05:00Z");
        Instant t3 = Instant.parse("2026-11-25T10:10:00Z");

        String fpActive = "v2|envoy|tg_dm_101|alice_ext|true|owner|envoy_proxy";
        String fpObserve = "v2|envoy|tg_dm_101|alice_ext|false|owner|envoy_proxy";

        honchoWatermarks.upsert(new HonchoWatermark(101L, "tg_101", "tg_dm_101", 42L, t1, t1, null));
        assertThat(honchoWatermarks.findByChatId(101L))
                .contains(new HonchoWatermark(101L, "tg_101", "tg_dm_101", 42L, t1, t1, null));

        honchoWatermarks.upsert(new HonchoWatermark(101L, "alice_ext", "tg_dm_101", 55L, t2, t2, fpActive));
        assertThat(honchoWatermarks.findByChatId(101L))
                .contains(new HonchoWatermark(101L, "alice_ext", "tg_dm_101", 55L, t2, t2, fpActive));

        assertThat(honchoWatermarks.updatePeerConfigFingerprint(101L, fpObserve, t3)).isEqualTo(1);
        assertThat(honchoWatermarks.updatePeerConfigFingerprint(999_999L, fpObserve, t3)).isZero();
        assertThat(honchoWatermarks.findByChatId(101L))
                .contains(new HonchoWatermark(101L, "alice_ext", "tg_dm_101", 55L, t2, t3, fpObserve));
        assertThat(honchoWatermarks.findAll()).containsExactly(
                new HonchoWatermark(101L, "alice_ext", "tg_dm_101", 55L, t2, t3, fpObserve));
    }

    @Test
    void mediaArtifactUpsertPreservesExistingTranscriptWhenUpdatingSummary() {
        Instant t1 = Instant.parse("2026-11-25T11:00:00Z");
        Instant t2 = Instant.parse("2026-11-25T11:01:00Z");

        mediaArtifacts.upsert(new MediaArtifact(
                202L,
                9001L,
                "voice",
                "audio/ogg",
                12_345L,
                6.5,
                "hey are we still on for friday",
                "casual",
                null,
                null,
                "whisper",
                t1,
                t1));

        int updated = mediaArtifacts.updateSummary(202L, 9001L, "Voice note asking about Friday plans", t2);
        assertThat(updated).isEqualTo(1);

        MediaArtifact stored = mediaArtifacts.findByChatIdAndMsgId(202L, 9001L).orElseThrow();
        assertThat(stored.transcript()).isEqualTo("hey are we still on for friday");
        assertThat(stored.summaryText()).isEqualTo("Voice note asking about Friday plans");
        assertThat(stored.updatedAt()).isEqualTo(t2);
    }

    @Test
    void surfacedAbortDeduplicatesJobId() {
        Instant now = Instant.parse("2026-11-25T12:00:00Z");

        assertThat(surfacedAborts.recordIfAbsent("job-abc", 303L, now)).isEqualTo(1);
        assertThat(surfacedAborts.recordIfAbsent("job-abc", 303L, now.plusSeconds(10))).isEqualTo(0);
        assertThat(surfacedAborts.existsByJobId("job-abc")).isTrue();
        assertThat(surfacedAborts.findByJobId("job-abc")).contains(new SurfacedAbort("job-abc", 303L, now));
    }

    @Test
    void scheduledWakePersistsCoalescesAndRedactsDialogTokenInToString() {
        Instant created = Instant.parse("2026-11-25T13:00:00Z");
        Instant rawWakeAt = Instant.parse("2026-11-25T13:02:00Z");
        Instant wakeAt = Instant.parse("2026-11-25T13:15:00Z");
        Instant earlierWake = Instant.parse("2026-11-25T13:05:00Z");
        Instant earlierRaw = Instant.parse("2026-11-25T13:01:00Z");
        Instant reclampedWake = Instant.parse("2026-11-25T13:10:00Z");

        long id = scheduledWakes.insert(new ScheduledWake(
                null,
                404L,
                "incoming_burst",
                wakeAt,
                rawWakeAt,
                "pending",
                "normal",
                "secret-dialog-token-value",
                created.plusSeconds(900),
                "{\"burst_count\":1}",
                created,
                created));

        assertThat(id).isPositive();
        assertThat(scheduledWakes.findById(id).orElseThrow().rawWakeAt()).isEqualTo(rawWakeAt);
        assertThat(scheduledWakes.findAllPending()).hasSize(1);
        assertThat(scheduledWakes.findDuePending(earlierWake)).isEmpty();

        scheduledWakes.coalesceWake(
                id,
                earlierWake,
                earlierRaw,
                "high",
                null,
                null,
                "{\"burst_count\":2}",
                created.plusSeconds(30));

        ScheduledWake afterCoalesce = scheduledWakes.findById(id).orElseThrow();
        assertThat(afterCoalesce.wakeAt()).isEqualTo(earlierWake);
        assertThat(afterCoalesce.rawWakeAt()).isEqualTo(earlierRaw);

        assertThat(scheduledWakes.updatePendingWakeAt(id, reclampedWake, created.plusSeconds(45))).isEqualTo(1);
        ScheduledWake afterReclamp = scheduledWakes.findById(id).orElseThrow();
        assertThat(afterReclamp.wakeAt()).isEqualTo(reclampedWake);
        assertThat(afterReclamp.rawWakeAt()).isEqualTo(earlierRaw);

        List<ScheduledWake> due = scheduledWakes.findDuePending(reclampedWake);
        assertThat(due).hasSize(1);
        assertThat(due.getFirst().urgency()).isEqualTo("high");
        assertThat(due.getFirst().cachedDialogToken()).isEqualTo("secret-dialog-token-value");
        assertThat(due.getFirst().toString()).doesNotContain("secret-dialog-token-value").contains("[REDACTED]");

        assertThat(scheduledWakes.updateStatus(id, "completed", earlierWake)).isEqualTo(1);
        assertThat(scheduledWakes.updatePendingWakeAt(id, wakeAt, created.plusSeconds(60))).isZero();
        assertThat(scheduledWakes.findPendingByChatId(404L)).isEmpty();
    }

    @Test
    void shadowDraftInsertAndResolveOnce() {
        Instant created = Instant.parse("2026-11-25T14:00:00Z");
        Instant resolved = Instant.parse("2026-11-25T14:02:00Z");

        shadowDrafts.insert(new ShadowDraft(
                "draft-1", 505L, "[\"sounds good!\",\"see you at 7\"]", "friend tone", "pending", 77L, created, null));

        assertThat(shadowDrafts.findPendingByChatId(505L)).hasSize(1);
        assertThat(shadowDrafts.resolve("draft-1", "approved", resolved)).isEqualTo(1);
        assertThat(shadowDrafts.resolve("draft-1", "discarded", resolved.plusSeconds(5))).isEqualTo(0);
        assertThat(shadowDrafts.findById("draft-1").orElseThrow().status()).isEqualTo("approved");
    }

    @Test
    void missionsAndDirectivesEnforceForeignKeysAndResolve() {
        Instant t1 = Instant.parse("2026-11-25T15:00:00Z");
        Instant t2 = Instant.parse("2026-11-25T15:30:00Z");

        assertThatThrownBy(() -> directives.insert(StateWebhookFixtures.directive(
                        "dir-orphan",
                        "missing-mission",
                        606L,
                        "Ask about Saturday",
                        "active",
                        null,
                        null,
                        t1,
                        t1,
                        null)))
                .isInstanceOf(UnableToExecuteStatementException.class);

        missions.insert(StateWebhookFixtures.mission(
                "mission-1",
                "Check Saturday hangout availability",
                "Dinner at 19:00",
                "active",
                t2,
                null,
                t1,
                t1,
                null));

        directives.insert(StateWebhookFixtures.directive(
                "dir-1",
                "mission-1",
                606L,
                "Ask Alice if she can join Saturday dinner",
                "active",
                null,
                t2,
                t1,
                t1,
                null));

        assertThat(directives.findActiveByChatId(606L)).hasSize(1);
        assertThat(directives.findByMissionId("mission-1")).hasSize(1);

        assertThat(directives.resolve("dir-1", "confirmed", "Alice is in", t2, t2)).isEqualTo(1);
        assertThat(directives.findActiveByChatId(606L)).isEmpty();

        assertThat(missions.updateStatus("mission-1", "completed", "1/1 confirmed", t2, t2)).isEqualTo(1);
        assertThat(missions.findByStatus("completed"))
                .extracting(Mission::missionId)
                .contains("mission-1");
    }

    @Test
    void v2MissionAndDirectiveFieldsDeadlineQueriesAndTelemetrySummary() {
        Instant t1 = Instant.parse("2026-11-26T10:00:00Z");
        Instant deadlinePast = Instant.parse("2026-11-26T10:30:00Z");
        Instant t2 = Instant.parse("2026-11-26T11:00:00Z");

        missions.insert(new Mission(
                "mission-v2",
                "Book dinner",
                "Peer explicitly confirms 7pm",
                "quorum_confirmed",
                2,
                "urgent",
                true,
                "Prefer Friday",
                "active",
                deadlinePast,
                null,
                t1,
                t1,
                null));

        assertThat(missions.countByStatus("active")).isGreaterThanOrEqualTo(1);
        assertThat(missions.findAll()).extracting(Mission::missionId).contains("mission-v2");
        assertThat(missions.findActiveWithDeadlineBefore(t2))
                .extracting(Mission::missionId)
                .contains("mission-v2");

        Mission loaded = missions.findById("mission-v2").orElseThrow();
        assertThat(loaded.definitionOfDone()).isEqualTo("Peer explicitly confirms 7pm");
        assertThat(loaded.completionMode()).isEqualTo("quorum_confirmed");
        assertThat(loaded.quorumCount()).isEqualTo(2);
        assertThat(loaded.urgency()).isEqualTo("urgent");
        assertThat(loaded.notifyOnProgress()).isTrue();

        directives.insert(StateWebhookFixtures.directive(
                "dir-v2-a",
                "mission-v2",
                801L,
                "Alice",
                "Ask Alice about dinner",
                "Alice gives yes/no",
                "active",
                null,
                null,
                null,
                false,
                deadlinePast,
                t1,
                t1,
                null));
        directives.insert(StateWebhookFixtures.directive(
                "dir-v2-b",
                "mission-v2",
                802L,
                "Bob",
                "Ask Bob about dinner",
                "Bob gives yes/no",
                "active",
                null,
                null,
                null,
                false,
                deadlinePast,
                t1,
                t1,
                null));

        assertThat(directives.resolveWithEvidence(
                        "dir-v2-a", "confirmed", "Alice confirmed", 555L, "yes 7pm works!", t2, t2))
                .isEqualTo(1);
        Directive resolvedA = directives.findById("dir-v2-a").orElseThrow();
        assertThat(resolvedA.evidenceMsgId()).isEqualTo(555L);
        assertThat(resolvedA.evidenceQuote()).isEqualTo("yes 7pm works!");
        assertThat(resolvedA.displayName()).isEqualTo("Alice");

        assertThat(directives.convertToWrapUp("dir-v2-b", "Wrap up politely", "Acknowledge", t2)).isEqualTo(1);
        Directive wrapB = directives.findById("dir-v2-b").orElseThrow();
        assertThat(wrapB.wrapUpOnly()).isTrue();
        assertThat(wrapB.instruction()).isEqualTo("Wrap up politely");

        assertThat(shadowDrafts.countPending()).isZero();
        assertThat(scheduledWakes.countPending()).isZero();
    }

    @Test
    void turnTelemetryInsertRecentAndCostSum() {
        Instant t1 = Instant.parse("2026-11-25T16:00:00Z");
        Instant t2 = Instant.parse("2026-11-25T16:01:00Z");

        long id1 = turnTelemetry.insert(StateWebhookFixtures.turnTelemetry(
                null, 707L, "tg-chat-707", "friend", "claude-sonnet", "5m", "send_message",
                1200, 80, 1200, 0, 0.45, 850L, t1));
        long id2 = turnTelemetry.insert(StateWebhookFixtures.turnTelemetry(
                null, 707L, "tg-chat-707", "friend", "claude-sonnet", "5m", "noop",
                1400, 15, 0, 1200, 0.12, 410L, t2));

        assertThat(id2).isGreaterThan(id1);
        assertThat(turnTelemetry.findRecentByChatId(707L, 5))
                .extracting(TurnTelemetry::terminalAction)
                .containsExactly("noop", "send_message");
        assertThat(turnTelemetry.sumCostRubSince(t1)).isCloseTo(0.57, org.assertj.core.data.Offset.offset(0.0001));

        TurnTelemetryRepository.TurnTelemetrySummary summary = turnTelemetry.summarizeSince(t1);
        assertThat(summary.turnCount()).isEqualTo(2);
        assertThat(summary.inputTokens()).isEqualTo(2600);
        assertThat(summary.outputTokens()).isEqualTo(95);
        assertThat(summary.cacheCreationInputTokens()).isEqualTo(1200);
        assertThat(summary.cacheReadInputTokens()).isEqualTo(1200);
        assertThat(summary.reasoningTokens()).isZero();
        assertThat(summary.costRub()).isCloseTo(0.57, org.assertj.core.data.Offset.offset(0.0001));
        assertThat(summary.costUsd()).isCloseTo(0.0, org.assertj.core.data.Offset.offset(0.0001));
    }

    @Test
    void turnTelemetryV5RoundTripAndBooleanNullHandling() {
        Instant t1 = Instant.parse("2026-12-02T10:00:00Z");
        Instant t2 = Instant.parse("2026-12-02T10:01:00Z");
        Instant t3 = Instant.parse("2026-12-02T10:02:00Z");

        long idTrue = turnTelemetry.insert(StateWebhookFixtures.turnTelemetry(
                null, 808L, "tg-chat-808-a", "friend", "openrouter:minimax/minimax-m2.5", "5m", "send_message",
                1000, 120, 400, 500, 0.25, 620L, t1,
                0.0042, 45, 2, 0.812, 18.5, "high", 0.35, Boolean.TRUE));
        long idFalse = turnTelemetry.insert(StateWebhookFixtures.turnTelemetry(
                null, 808L, "tg-chat-808-a", "friend", "openrouter:minimax/minimax-m2.5", "5m", "send_message",
                800, 90, 0, 700, null, 410L, t2,
                null, 15, 1, 0.540, 9.0, "low", 0.72, Boolean.FALSE));
        long idNull = turnTelemetry.insert(StateWebhookFixtures.turnTelemetry(
                null, 808L, "tg-chat-808-a", "friend", "openrouter:minimax/minimax-m2.5", "5m", "escalate_to_owner",
                0, 0, 0, 0, null, 0L, t3,
                null, 0, 0, null, null, null, null, null));

        TurnTelemetry r1 = turnTelemetry.findById(idTrue).orElseThrow();
        assertThat(r1.costUsd()).isCloseTo(0.0042, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(r1.reasoningTokens()).isEqualTo(45);
        assertThat(r1.toolRounds()).isEqualTo(2);
        assertThat(r1.focusAfter()).isCloseTo(0.812, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(r1.holdInChatSec()).isCloseTo(18.5, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(r1.pacingDwell()).isEqualTo("high");
        assertThat(r1.pacingPatience()).isCloseTo(0.35, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(r1.pacingLlmClassified()).isEqualTo(Boolean.TRUE);

        TurnTelemetry r2 = turnTelemetry.findById(idFalse).orElseThrow();
        assertThat(r2.costUsd()).isNull();
        assertThat(r2.reasoningTokens()).isEqualTo(15);
        assertThat(r2.toolRounds()).isEqualTo(1);
        assertThat(r2.pacingDwell()).isEqualTo("low");
        assertThat(r2.pacingLlmClassified()).isEqualTo(Boolean.FALSE);

        TurnTelemetry r3 = turnTelemetry.findById(idNull).orElseThrow();
        assertThat(r3.costUsd()).isNull();
        assertThat(r3.reasoningTokens()).isZero();
        assertThat(r3.toolRounds()).isZero();
        assertThat(r3.focusAfter()).isNull();
        assertThat(r3.holdInChatSec()).isNull();
        assertThat(r3.pacingDwell()).isNull();
        assertThat(r3.pacingPatience()).isNull();
        assertThat(r3.pacingLlmClassified()).isNull();

        List<TurnTelemetry> recent = turnTelemetry.findRecentByChatId(808L, 10);
        assertThat(recent).extracting(TurnTelemetry::pacingLlmClassified)
                .containsExactly(null, Boolean.FALSE, Boolean.TRUE);

        TurnTelemetryRepository.TurnTelemetrySummary summary = turnTelemetry.summarizeSince(t1);
        assertThat(summary.turnCount()).isEqualTo(3);
        assertThat(summary.reasoningTokens()).isEqualTo(60);
        assertThat(summary.costUsd()).isCloseTo(0.0042, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(summary.costRub()).isCloseTo(0.25, org.assertj.core.data.Offset.offset(1e-6));
    }

    @Test
    void chatSettingsRepositoryEnforcesConstraintsAndUpsertsPreservingCreatedAt() {
        Instant t1 = Instant.parse("2026-12-01T10:00:00Z");
        Instant t2 = Instant.parse("2026-12-01T10:05:00Z");

        chatSettings.upsertConfiguration(909L, "[\"friend\",\"shadow\"]", "alice_ext", t1);
        ChatSettings initial = chatSettings.findByChatId(909L).orElseThrow();
        assertThat(initial.tagsJson()).isEqualTo("[\"friend\",\"shadow\"]");
        assertThat(initial.externalPeerId()).isEqualTo("alice_ext");
        assertThat(initial.autonomyPaused()).isFalse();
        assertThat(initial.createdAt()).isEqualTo(t1);
        assertThat(initial.updatedAt()).isEqualTo(t1);

        chatSettings.pauseChat(909L, "large_video", t2, t2);
        ChatSettings paused = chatSettings.findByChatId(909L).orElseThrow();
        assertThat(paused.tagsJson()).isEqualTo("[\"friend\",\"shadow\"]");
        assertThat(paused.externalPeerId()).isEqualTo("alice_ext");
        assertThat(paused.autonomyPaused()).isTrue();
        assertThat(paused.autonomyPausedReason()).isEqualTo("large_video");
        assertThat(paused.pausedAt()).isEqualTo(t2);
        assertThat(paused.createdAt()).isEqualTo(t1);
        assertThat(paused.updatedAt()).isEqualTo(t2);

        assertThatThrownBy(() -> jdbi.useHandle(handle -> handle.execute("""
                        INSERT INTO chat_settings (chat_id, tags_json, autonomy_paused, created_at, updated_at)
                        VALUES (910, '[]', 2, '2026-12-01T10:00:00Z', '2026-12-01T10:00:00Z')
                        """)))
                .isInstanceOf(UnableToExecuteStatementException.class);
    }

    @Test
    void policyOverrideRepositorySupportsCrudAndEnforcesScopeConstraint() {
        Instant t1 = Instant.parse("2026-12-01T10:00:00Z");
        Instant t2 = Instant.parse("2026-12-01T10:05:00Z");

        policyOverrides.upsert(new PolicyOverride("chat", "909", "mode", "\"shadow_draft\"", t1, "admin"));
        policyOverrides.upsert(new PolicyOverride("defaults", "global", "typing_patience", "0.8", t1, "admin"));
        assertThat(policyOverrides.findOne("chat", "909", "mode")).isPresent();
        assertThat(policyOverrides.findByScope("chat", "909")).hasSize(1);
        assertThat(policyOverrides.countAll()).isEqualTo(2);

        policyOverrides.upsert(new PolicyOverride("chat", "909", "mode", "\"observe_only\"", t2, "mcp"));
        assertThat(policyOverrides.findOne("chat", "909", "mode").orElseThrow().valueJson())
                .isEqualTo("\"observe_only\"");
        assertThat(policyOverrides.deleteField("chat", "909", "mode")).isEqualTo(1);
        assertThat(policyOverrides.deleteScope("defaults", "global")).isEqualTo(1);
        assertThat(policyOverrides.countAll()).isZero();

        assertThatThrownBy(() -> policyOverrides.upsert(
                        new PolicyOverride("invalid_scope", "global", "mode", "\"ignore\"", t1, "admin")))
                .isInstanceOf(UnableToExecuteStatementException.class);
    }

    @Test
    void supportsBatchMediaLookupAndGlobalPendingDraftsAndActiveDirectives() {
        Instant t1 = Instant.parse("2026-12-01T10:00:00Z");
        Instant t2 = Instant.parse("2026-12-01T10:05:00Z");
        Instant t3 = Instant.parse("2026-12-01T10:10:00Z");

        mediaArtifacts.upsert(new MediaArtifact(
                801L, 11L, "voice", "audio/ogg", 1024L, 3.2, "hey there", "warm", null, null, "stt", t1, t1));
        mediaArtifacts.upsert(new MediaArtifact(
                801L, 12L, "photo", "image/jpeg", 2048L, null, null, null, "coffee cup", null, "vision", t2, t2));
        mediaArtifacts.upsert(new MediaArtifact(
                802L, 11L, "voice", "audio/ogg", 512L, 1.0, "other chat", null, null, null, "stt", t1, t1));

        assertThat(mediaArtifacts.findByChatIdAndMsgIds(801L, List.of())).isEmpty();
        assertThat(mediaArtifacts.findByChatIdAndMsgIds(801L, List.of(11L, 12L, 99L)))
                .extracting(MediaArtifact::msgId)
                .containsExactlyInAnyOrder(11L, 12L);

        shadowDrafts.insert(new ShadowDraft("d-old", 801L, "[\"hi\"]", "note1", "pending", 11L, t1, null));
        shadowDrafts.insert(new ShadowDraft("d-new", 802L, "[\"yo\"]", "note2", "pending", 12L, t3, null));
        shadowDrafts.insert(new ShadowDraft("d-done", 801L, "[\"ok\"]", null, "approved", 13L, t2, t3));

        assertThat(shadowDrafts.findAllPending())
                .extracting(ShadowDraft::draftId)
                .containsExactly("d-new", "d-old");

        directives.insert(new Directive(
                "dir-a1", null, 801L, "Alice", "ask about Friday", "confirmed", true, "active",
                null, null, null, false, false, t3, t1, t1, null));
        directives.insert(new Directive(
                "dir-a2", null, 802L, "Bob", "follow up", "confirmed", false, "confirmed",
                "done", null, null, false, false, t3, t2, t2, t3));

        assertThat(directives.findAllActive())
                .extracting(Directive::directiveId)
                .contains("dir-a1")
                .doesNotContain("dir-a2");
    }

    @Test
    void v16DirectiveTemporaryAutonomyQueriesAndDeadlineSweep() {
        Instant t0 = Instant.parse("2026-12-20T10:00:00Z");
        Instant earlierDeadline = t0.plusSeconds(300);
        Instant laterDeadline = t0.plusSeconds(900);
        Instant expiredDeadline = t0.minusSeconds(60);

        missions.insert(StateWebhookFixtures.mission(
                "mission-closed", "Wrap up mission", "Done", "completed", laterDeadline, "1 confirmed", t0, t0, t0));

        directives.insert(new Directive(
                "dir-ta-late", "mission-closed", 901L, "Alice", "late wrap-up", "Close loop", false, "active",
                null, null, null, true, true, laterDeadline, t0, t0, null));
        directives.insert(new Directive(
                "dir-ta-early", "mission-closed", 901L, "Alice", "early active", "Close loop", false, "active",
                null, null, null, false, true, earlierDeadline, t0, t0, null));
        directives.insert(new Directive(
                "dir-ta-expired", "mission-closed", 901L, "Alice", "expired wrap-up", "Close loop", false, "active",
                null, null, null, true, true, expiredDeadline, t0, t0, null));
        directives.insert(new Directive(
                "dir-ta-null-dl", null, 901L, "Alice", "no deadline", "Close loop", false, "active",
                null, null, null, false, true, null, t0, t0, null));
        directives.insert(new Directive(
                "dir-ta-resolved", null, 902L, "Bob", "resolved ok", "Done", false, "confirmed",
                "yes", 5L, "ok", false, true, laterDeadline, t0, t0.plusSeconds(10), t0.plusSeconds(10)));
        directives.insert(new Directive(
                "dir-ta-cancelled", null, 902L, "Bob", "cancelled", "Done", false, "cancelled",
                "stopped", null, null, false, true, laterDeadline, t0, t0.plusSeconds(20), t0.plusSeconds(20)));

        assertThat(directives.findActiveTemporaryAutonomyByChatId(901L, t0))
                .extracting(Directive::directiveId)
                .containsExactly("dir-ta-early", "dir-ta-late", "dir-ta-null-dl");
        assertThat(directives.findAllActiveWithDeadlineBefore(t0))
                .extracting(Directive::directiveId)
                .contains("dir-ta-expired")
                .doesNotContain("dir-ta-early", "dir-ta-late", "dir-ta-null-dl");
        assertThat(directives.findLatestResolvedTemporaryAutonomyByChatId(902L, t0))
                .map(Directive::directiveId)
                .contains("dir-ta-resolved");
        assertThat(directives.findLatestResolvedTemporaryAutonomyByChatId(902L, t0.plusSeconds(15)))
                .isEmpty();
        assertThat(directives.findById("dir-ta-late").orElseThrow().temporaryAutonomy()).isTrue();
    }

    @Test
    void sumsTranscriptCharsByMsgIdWindowAndFallsBackToCreatedAtWhenMinMsgIdIsNull() {
        Instant now = Instant.parse("2026-12-07T12:00:00Z");
        Instant sevenDaysAgo = now.minusSeconds(7L * 86_400L);

        // Chat 810 has volume_min_msg_id = 100: msg 99 (recent timestamp) excluded, msg 100 (old timestamp) included.
        mediaArtifacts.upsert(new MediaArtifact(
                810L, 99L, "voice", "audio/ogg", 100L, 1.0, "before window", null, null, null, "stt",
                now.minusSeconds(3600), now.minusSeconds(3600)));
        mediaArtifacts.upsert(new MediaArtifact(
                810L, 100L, "voice", "audio/ogg", 100L, 1.0, "hello", null, null, null, "stt",
                sevenDaysAgo.minusSeconds(86_400), sevenDaysAgo.minusSeconds(86_400)));
        mediaArtifacts.upsert(new MediaArtifact(
                810L, 101L, "photo", "image/jpeg", 200L, null, null, null, "img", null, "vision",
                now.minusSeconds(1800), now.minusSeconds(1800)));
        mediaArtifacts.upsert(new MediaArtifact(
                810L, 102L, "voice", "audio/ogg", 150L, 2.0, "world!", null, null, null, "stt",
                now.minusSeconds(600), now.minusSeconds(600)));

        // Chat 811 has volume_min_msg_id = null (voice-only chat): falls back to created_at >= since (handles sub-second timestamps).
        mediaArtifacts.upsert(new MediaArtifact(
                811L, 50L, "voice", "audio/ogg", 100L, 1.0, "expired", null, null, null, "stt",
                sevenDaysAgo.minusSeconds(60), sevenDaysAgo.minusSeconds(60)));
        mediaArtifacts.upsert(new MediaArtifact(
                811L, 51L, "voice", "audio/ogg", 100L, 1.0, "voice note", null, null, null, "stt",
                sevenDaysAgo.plusNanos(500_000_000L), sevenDaysAgo.plusNanos(500_000_000L)));

        assertThat(mediaArtifacts.sumTranscriptCharsByChatId(Map.of(), sevenDaysAgo)).isEmpty();

        Map<Long, Long> minMsgIdByChatId = new LinkedHashMap<>();
        minMsgIdByChatId.put(810L, 100L);
        minMsgIdByChatId.put(811L, null);
        minMsgIdByChatId.put(812L, null);

        Map<Long, Long> sums = mediaArtifacts.sumTranscriptCharsByChatId(minMsgIdByChatId, sevenDaysAgo);
        assertThat(sums)
                .containsEntry(810L, 11L)
                .containsEntry(811L, 10L)
                .doesNotContainKey(812L);
    }
}
