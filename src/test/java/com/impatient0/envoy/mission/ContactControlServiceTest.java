package com.impatient0.envoy.mission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.InboxDialogSummary;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.MissionFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class ContactControlServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private ContactSettingsService contactSettingsService;
    private MediaArtifactRepository mediaArtifactRepository;
    private DirectiveRepository directiveRepository;
    private PolicyResolver policyResolver;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("contact-control.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        mediaArtifactRepository = stateConfig.mediaArtifactRepository(jdbi);
        directiveRepository = stateConfig.directiveRepository(jdbi);
        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        policyResolver = PolicyResolver.forStaticCatalog(catalog);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(
                jdbi, catalog, JSON_MAPPER, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void paginatesInboxDialogsAndPreservesPausedChatWhenHumanMessagePredatesPause() {
        contactSettingsService.updateSettings(10L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.pauseChat(10L, "manual hold");

        TgCadenceReadOnlyOperations paginatedRo = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                if (query.cursor() == null) {
                    return new InboxStatusResponse(
                            "offline",
                            false,
                            null,
                            List.of(McpFixtures.inboxDialogSummary(
                                    10L, "Alice", "alice", "offline", null, false, 4,
                                    false, false, NOW.minusSeconds(30).getEpochSecond(), null, null, null, null)),
                            "page-2");
                }
                return new InboxStatusResponse(
                        "offline",
                        false,
                        null,
                        List.of(McpFixtures.inboxDialogSummary(
                                20L, "Bob", null, "offline", null, false, 0,
                                false, false, null, null, null, null, null)),
                        null);
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new UnsupportedOperationException();
            }
        };

        ContactControlService service = MissionFixtures.contactControlServiceBuilder()
                .contactSettingsService(contactSettingsService)
                .policyResolver(policyResolver)
                .tgCadenceReadOnly(paginatedRo)
                .mediaArtifactRepository(mediaArtifactRepository)
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .build();
        List<ContactControlService.ContactSummary> contacts = service.listContacts(null, null, false, true, false, null);

        assertThat(contacts).hasSize(2);
        assertThat(contacts.get(0).chatId()).isEqualTo(10L);
        assertThat(contacts.get(0).autonomyPaused()).isTrue();
        assertThat(contacts.get(0).unreadCount()).isEqualTo(4);
        assertThat(contacts.get(1).chatId()).isEqualTo(20L);
        assertThat(contacts.get(1).configured()).isFalse();
        assertThat(contacts.get(1).policyProfile()).isEqualTo("untagged");
    }

    @Test
    void pauseChatCancelsPendingTimersAndSurvivesControlClientFailure() {
        List<Long> cancelledTimerChats = new ArrayList<>();
        TgCadenceControlClient failingControlClient = new TgCadenceControlClient(
                JSON_MAPPER, () -> { throw new UnsupportedOperationException(); }) {
            @Override
            public CancelOutboundJobsResponse cancelOutboundJobs(long chatId, String reason) {
                throw new IllegalStateException("tg-cadence unreachable");
            }

            @Override
            public MintedDialogTokenResponse mintDialogToken(long chatId, String mode, Integer ttlSec) {
                throw new UnsupportedOperationException();
            }
        };

        ContactControlService service = MissionFixtures.contactControlServiceBuilder()
                .contactSettingsService(contactSettingsService)
                .policyResolver(policyResolver)
                .pendingTimerCanceller(cancelledTimerChats::add)
                .controlClient(failingControlClient)
                .mediaArtifactRepository(mediaArtifactRepository)
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .build();

        ContactControlService.ContactSummary paused = service.pauseChat(501L, "escalated");
        assertThat(paused.autonomyPaused()).isTrue();
        assertThat(paused.autonomyPausedReason()).isEqualTo("escalated");
        assertThat(cancelledTimerChats).containsExactly(501L);
    }

    @Test
    void enrichMetadataPopulatesConfiguredListGetContactAndPauseResumeWithGracefulFallback() {
        contactSettingsService.updateSettings(10L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.pauseChat(10L, "manual hold");

        TgCadenceReadOnlyOperations ro = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                return new InboxStatusResponse(
                        "offline",
                        false,
                        null,
                        List.of(
                                McpFixtures.inboxDialogSummary(
                                        10L, "Alice", "alice", "offline", null, false, 3,
                                        false, false, null, null, null, null, null),
                                McpFixtures.inboxDialogSummary(
                                        20L, "Bob", "bob", "offline", null, false, 1,
                                        false, false, null, null, null, null, null)),
                        null);
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                assertThat(limit).isEqualTo(1);
                return McpFixtures.readChatResponse(
                        chatId,
                        "Alice",
                        "alice",
                        "offline",
                        null,
                        false,
                        3,
                        false,
                        NOW.plusSeconds(60).getEpochSecond(),
                        null,
                        null,
                        List.of(),
                        false,
                        null,
                        null,
                        false,
                        null);
            }
        };

        ContactControlService service = MissionFixtures.contactControlServiceBuilder()
                .contactSettingsService(contactSettingsService)
                .policyResolver(policyResolver)
                .tgCadenceReadOnly(ro)
                .mediaArtifactRepository(mediaArtifactRepository)
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .build();

        // Configured-only list with enrichMetadata=true populates display_name without pulling in unconfigured 20L
        List<ContactControlService.ContactSummary> enrichedList =
                service.listContacts(null, null, false, false, true, null);
        assertThat(enrichedList).hasSize(1);
        assertThat(enrichedList.getFirst().chatId()).isEqualTo(10L);
        assertThat(enrichedList.getFirst().displayName()).isEqualTo("Alice");
        assertThat(enrichedList.getFirst().username()).isEqualTo("alice");
        assertThat(enrichedList.getFirst().unreadCount()).isEqualTo(3);

        // getContact enriches metadata via read_chat and reconciles last_human_message_at > paused_at
        ContactControlService.ContactSummary detail = service.getContact(10L);
        assertThat(detail.displayName()).isEqualTo("Alice");
        assertThat(detail.username()).isEqualTo("alice");
        assertThat(detail.unreadCount()).isEqualTo(3);
        assertThat(detail.autonomyPaused()).isFalse();

        // pauseChat / resumeChat with enrichMetadata=true preserve display_name
        ContactControlService.ContactSummary paused = service.pauseChat(10L, "admin hold", true);
        assertThat(paused.autonomyPaused()).isTrue();
        assertThat(paused.displayName()).isEqualTo("Alice");

        ContactControlService.ContactSummary resumed = service.resumeChat(10L, true);
        assertThat(resumed.autonomyPaused()).isFalse();
        assertThat(resumed.displayName()).isEqualTo("Alice");

        // Graceful degradation when /mcp/ro is unreachable
        TgCadenceReadOnlyOperations failingRo = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new IllegalStateException("connector offline");
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new IllegalStateException("connector offline");
            }
        };
        ContactControlService degraded = MissionFixtures.contactControlServiceBuilder()
                .contactSettingsService(contactSettingsService)
                .policyResolver(policyResolver)
                .tgCadenceReadOnly(failingRo)
                .mediaArtifactRepository(mediaArtifactRepository)
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .build();
        List<ContactControlService.ContactSummary> degradedList =
                degraded.listContacts(null, null, false, false, true, null);
        assertThat(degradedList).hasSize(1);
        assertThat(degradedList.getFirst().displayName()).isNull();
        assertThat(degraded.getContact(10L).displayName()).isNull();
    }

    @Test
    void pauseChatCancelsInFlightTurnAlongsideTimersAndOutboundJobs() throws Exception {
        CountDownLatch turnStarted = new CountDownLatch(1);
        CountDownLatch turnInterrupted = new CountDownLatch(1);
        AtomicInteger lateSendAttempted = new AtomicInteger(0);
        List<Long> cancelledTimerChats = new ArrayList<>();
        List<String> cancelledOutboundReasons = new ArrayList<>();

        TgCadenceControlClient controlClient = new TgCadenceControlClient(
                JSON_MAPPER, () -> { throw new UnsupportedOperationException(); }) {
            @Override
            public CancelOutboundJobsResponse cancelOutboundJobs(long chatId, String reason) {
                cancelledOutboundReasons.add(chatId + ":" + reason);
                return new CancelOutboundJobsResponse("cancelled", chatId, 1, false);
            }

            @Override
            public MintedDialogTokenResponse mintDialogToken(long chatId, String mode, Integer ttlSec) {
                throw new UnsupportedOperationException();
            }
        };

        try (com.impatient0.envoy.runner.DialogActorCoordinator coordinator =
                RunnerFixtures.dialogActorCoordinator(ctx -> {
                    turnStarted.countDown();
                    try {
                        Thread.sleep(5_000);
                        lateSendAttempted.incrementAndGet();
                    } catch (InterruptedException ex) {
                        turnInterrupted.countDown();
                        throw ex;
                    }
                })) {
            coordinator.submit(RunnerFixtures.proactiveWakeTrigger(
                    0L, 601L, "mission", null, "http://127.0.0.1:8765/mcp/dialog", null, null));
            assertThat(turnStarted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(coordinator.isRunning(601L)).isTrue();

            ContactControlService service = MissionFixtures.contactControlServiceBuilder()
                    .contactSettingsService(contactSettingsService)
                    .policyResolver(policyResolver)
                    .pendingTimerCanceller(cancelledTimerChats::add)
                    .inFlightTurnCanceller(coordinator::cancelChat)
                    .controlClient(controlClient)
                    .mediaArtifactRepository(mediaArtifactRepository)
                    .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                    .build();

            ContactControlService.ContactSummary paused = service.pauseChat(601L, "operator_pause");
            assertThat(paused.autonomyPaused()).isTrue();
            assertThat(turnInterrupted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(lateSendAttempted.get()).isZero();
            assertThat(cancelledTimerChats).containsExactly(601L);
            assertThat(cancelledOutboundReasons).containsExactly("601:operator_pause");
        }
    }

    @Test
    void computesSevenDayVolumeFromConnectorTextAndLocalTranscriptsAndOmitsWhenUnavailable() {
        contactSettingsService.updateSettings(10L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(20L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(30L, List.of("friend"), null, false, null, false, "test");

        // Chat 10: volume_min_msg_id=100 (msg 99 excluded even though recent; msg 100 included).
        mediaArtifactRepository.upsert(new MediaArtifact(
                10L, 99L, "voice", "audio/ogg", 100L, 1.0, "excluded old", null, null, null, "stt",
                NOW.minusSeconds(3600), NOW.minusSeconds(3600)));
        mediaArtifactRepository.upsert(new MediaArtifact(
                10L, 100L, "voice", "audio/ogg", 100L, 1.0, "voice1", null, null, null, "stt",
                NOW.minus(Duration.ofDays(8)), NOW.minus(Duration.ofDays(8))));

        // Chat 20: voice-only (volume_chars=0, volume_min_msg_id=null -> falls back to created_at >= NOW - 7d).
        mediaArtifactRepository.upsert(new MediaArtifact(
                20L, 9L, "voice", "audio/ogg", 100L, 1.0, "expired", null, null, null, "stt",
                NOW.minus(Duration.ofDays(9)), NOW.minus(Duration.ofDays(9))));
        mediaArtifactRepository.upsert(new MediaArtifact(
                20L, 10L, "voice", "audio/ogg", 100L, 1.0, "voice only", null, null, null, "stt",
                NOW.minus(Duration.ofDays(2)), NOW.minus(Duration.ofDays(2))));

        List<Integer> observedWindows = new ArrayList<>();
        TgCadenceReadOnlyOperations ro = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                observedWindows.add(query.volumeWindowDays());
                if (query.volumeWindowDays() == null) {
                    return new InboxStatusResponse(
                            "offline",
                            false,
                            null,
                            List.of(McpFixtures.inboxDialogSummary(
                                    10L, "Alice", "alice", "offline", null, false, 0,
                                    false, false, null, NOW.minusSeconds(60).getEpochSecond(), null, null, null)),
                            null);
                }
                return new InboxStatusResponse(
                        "offline",
                        false,
                        null,
                        List.of(
                                new InboxDialogSummary(
                                        10L, "Alice", "alice", "offline", null, false, 0,
                                        false, false, null, NOW.minusSeconds(60).getEpochSecond(),
                                        null, null, null, 500L, 100L),
                                new InboxDialogSummary(
                                        20L, "Voice", "voice", "offline", null, false, 0,
                                        false, false, null, NOW.minusSeconds(120).getEpochSecond(),
                                        null, null, null, 0L, null),
                                new InboxDialogSummary(
                                        30L, "Legacy", "legacy", "offline", null, false, 0,
                                        false, false, null, NOW.minusSeconds(180).getEpochSecond(),
                                        null, null, null, null, null)),
                        null);
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new UnsupportedOperationException();
            }
        };

        ContactControlService service = MissionFixtures.contactControlServiceBuilder()
                .contactSettingsService(contactSettingsService)
                .policyResolver(policyResolver)
                .tgCadenceReadOnly(ro)
                .mediaArtifactRepository(mediaArtifactRepository)
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .build();

        // Non-admin /mcp list_contacts path omits volume_window_days and leaves volume_7d_* null.
        List<ContactControlService.ContactSummary> mcpSummaries = service.listContacts(null, null, false, false, false, null);
        assertThat(observedWindows).isEmpty();
        assertThat(mcpSummaries).allSatisfy(s -> {
            assertThat(s.volume7dChars()).isNull();
            assertThat(s.volume7dTextChars()).isNull();
            assertThat(s.volume7dTranscriptChars()).isNull();
        });

        // Non-admin listContacts with includeUnconfigured=true omits volume_window_days.
        service.listContacts(null, null, false, true, false, null);
        assertThat(observedWindows).containsExactly((Integer) null);

        // Admin Dashboard path requests volume_window_days=7 and joins STT transcripts.
        List<ContactControlService.ContactSummary> adminSummaries =
                service.listContacts(null, null, false, false, true, 7);
        assertThat(observedWindows).containsExactly(null, 7);
        assertThat(adminSummaries).hasSize(3);

        ContactControlService.ContactSummary alice = adminSummaries.get(0);
        assertThat(alice.chatId()).isEqualTo(10L);
        assertThat(alice.volume7dTextChars()).isEqualTo(500L);
        assertThat(alice.volume7dTranscriptChars()).isEqualTo(6L);
        assertThat(alice.volume7dChars()).isEqualTo(506L);

        ContactControlService.ContactSummary voice = adminSummaries.get(1);
        assertThat(voice.chatId()).isEqualTo(20L);
        assertThat(voice.volume7dTextChars()).isZero();
        assertThat(voice.volume7dTranscriptChars()).isEqualTo(10L);
        assertThat(voice.volume7dChars()).isEqualTo(10L);

        ContactControlService.ContactSummary legacy = adminSummaries.get(2);
        assertThat(legacy.chatId()).isEqualTo(30L);
        assertThat(legacy.volume7dChars()).isNull();
        assertThat(legacy.volume7dTextChars()).isNull();
        assertThat(legacy.volume7dTranscriptChars()).isNull();
    }

    @Test
    void listContactsForMcpPopulatesEligibilityHandlesChatIdsAndSetChatPauseValidatesReason() {
        contactSettingsService.updateSettings(10L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(20L, List.of("friend", "shadow"), null, false, null, false, "test");
        contactSettingsService.updateSettings(30L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.pauseChat(30L, "manual_hold");

        TgCadenceReadOnlyOperations ro = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                return new InboxStatusResponse(
                        "offline",
                        false,
                        null,
                        List.of(
                                McpFixtures.inboxDialogSummary(
                                        10L, "Alice", "alice", "offline", null, false, 0,
                                        false, false, null, null, null, null, null),
                                McpFixtures.inboxDialogSummary(
                                        30L, "Cara", "cara", "offline", null, false, 1,
                                        false, false, NOW.plusSeconds(10).getEpochSecond(), null, null, null, null)),
                        null);
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new UnsupportedOperationException();
            }
        };

        ContactControlService service = MissionFixtures.contactControlServiceBuilder()
                .contactSettingsService(contactSettingsService)
                .policyResolver(policyResolver)
                .tgCadenceReadOnly(ro)
                .mediaArtifactRepository(mediaArtifactRepository)
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .build();

        // Filtered browsing mode sets found=true and eligibility for every contact
        List<ContactControlService.McpContactSummary> browsed =
                service.listContactsForMcp(null, null, null, false, false);
        assertThat(browsed).hasSize(3);
        assertThat(browsed.get(0).found()).isTrue();
        assertThat(browsed.get(0).policyMode()).isEqualTo("autonomous");
        assertThat(browsed.get(0).effectiveMode()).isEqualTo("autonomous");
        assertThat(browsed.get(0).temporaryAutonomyActive()).isFalse();
        assertThat(browsed.get(0).outreachEligible()).isTrue();
        assertThat(browsed.get(0).shadowDraftEligible()).isTrue();
        assertThat(browsed.get(0).temporaryAutonomyEligible()).isTrue();
        assertThat(browsed.get(0).ineligibleReason()).isNull();
        assertThat(browsed.get(1).outreachEligible()).isFalse();
        assertThat(browsed.get(1).shadowDraftEligible()).isTrue();
        assertThat(browsed.get(1).temporaryAutonomyEligible()).isTrue();
        assertThat(browsed.get(1).ineligibleReason()).isEqualTo("shadow_draft_only");
        assertThat(browsed.get(2).temporaryAutonomyEligible()).isFalse();
        assertThat(browsed.get(2).ineligibleReason()).isEqualTo("autonomy_paused");

        // Exact chat_ids lookup deduplicates preserving order, reconciles 30L, and marks 999L not_found
        List<ContactControlService.McpContactSummary> batch =
                service.listContactsForMcp(List.of(30L, 999L, 10L, 30L), null, null, false, false);
        assertThat(batch).extracting(ContactControlService.McpContactSummary::chatId)
                .containsExactly(30L, 999L, 10L);
        assertThat(batch.get(0).found()).isTrue();
        assertThat(batch.get(0).autonomyPaused()).isFalse();
        assertThat(batch.get(0).outreachEligible()).isTrue();
        assertThat(batch.get(0).temporaryAutonomyEligible()).isTrue();
        assertThat(batch.get(1).found()).isFalse();
        assertThat(batch.get(1).effectiveMode()).isNull();
        assertThat(batch.get(1).temporaryAutonomyActive()).isFalse();
        assertThat(batch.get(1).outreachEligible()).isFalse();
        assertThat(batch.get(1).shadowDraftEligible()).isFalse();
        assertThat(batch.get(1).temporaryAutonomyEligible()).isFalse();
        assertThat(batch.get(1).ineligibleReason()).isEqualTo("not_found");
        assertThat(batch.get(2).found()).isTrue();
        assertThat(batch.get(2).outreachEligible()).isTrue();

        // Reject combining chat_ids with filter parameters or empty chat_ids
        assertThatThrownBy(() -> service.listContactsForMcp(List.of(), null, null, false, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.listContactsForMcp(List.of(10L), List.of("friend"), null, false, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.listContactsForMcp(List.of(10L), null, "autonomous", false, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.listContactsForMcp(List.of(10L), null, null, true, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.listContactsForMcp(List.of(10L), null, null, false, true))
                .isInstanceOf(IllegalArgumentException.class);

        // setChatPause validates reason presence/absence
        ContactControlService.ContactSummary paused = service.setChatPause(10L, true, "manual hold");
        assertThat(paused.autonomyPaused()).isTrue();
        assertThat(paused.autonomyPausedReason()).isEqualTo("manual hold");
        assertThatThrownBy(() -> service.setChatPause(10L, false, "should fail"))
                .isInstanceOf(IllegalArgumentException.class);
        ContactControlService.ContactSummary resumed = service.setChatPause(10L, false, null);
        assertThat(resumed.autonomyPaused()).isFalse();
        ContactControlService.ContactSummary resumedBlankReason = service.setChatPause(10L, false, "   ");
        assertThat(resumedBlankReason.autonomyPaused()).isFalse();
    }

    @Test
    void exposesEffectiveModeAndTemporaryAutonomyStatusWhilePreservingBasePolicyMode() {
        contactSettingsService.updateSettings(40L, List.of("friend"), PolicyMode.OBSERVE_ONLY, false, null, false, "test");
        directiveRepository.insert(new Directive(
                "dir-temp-40", null, 40L, "Dana", "Follow up", "Dana replies", false, "active",
                null, null, null, false, true, NOW.plusSeconds(600), NOW, NOW, null));

        // Base untagged/no-send-tool check via custom catalog
        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        var noSendProfiles = new java.util.LinkedHashMap<>(base.primaryProfiles());
        PolicyCatalog.PrimaryProfile friend = noSendProfiles.get("friend");
        noSendProfiles.put("nosend", new PolicyCatalog.PrimaryProfile(
                "nosend", friend.priority(), PolicyMode.OBSERVE_ONLY, friend.honchoSync(),
                friend.allowedHonchoScopes(), "none", friend.model(), friend.reasoningEffort(),
                friend.cacheTtl(), friend.sessionIdleTtl(), friend.coldStartVoiceNotes(), friend.instructions(),
                friend.pickupCurve(), friend.mediaRules(), friend.explicitAvailabilityWindows(),
                friend.explicitAllowEmergencyQuietHoursBypass(), friend.styleSampleTurns(),
                friend.sttModel(), friend.sttExtractTone(), friend.visionSummaryModel(),
                friend.initialHistoryBudgetTokens(), friend.dynamicContextBudgetTokens(),
                friend.typingPatience(), friend.description(), friend.focus(), friend.takeoverCooldown(),
                friend.styleProfile(), friend.explicitStyleProfile()));
        PolicyCatalog customCatalog = new PolicyCatalog(
                base.defaults(), base.toolpacks(), noSendProfiles, base.modifiers(), base.chatOverrides());
        Jdbi customJdbi = new StateConfiguration().jdbi(dataSource);
        var overrideRepo = customJdbi.onDemand(com.impatient0.envoy.state.PolicyOverrideRepository.class);
        var styleRepo = customJdbi.onDemand(com.impatient0.envoy.state.StyleLibraryRepository.class);
        var customCatalogProvider = new com.impatient0.envoy.policy.CompositePolicyCatalogProvider(
                com.impatient0.envoy.policy.PolicyCatalogProvider.staticCatalog(customCatalog),
                overrideRepo,
                styleRepo,
                new PolicyLoader(),
                JSON_MAPPER,
                Clock.fixed(NOW, ZoneOffset.UTC));
        PolicyResolver customResolver = new PolicyResolver(customCatalogProvider);
        var customOverrideService = new com.impatient0.envoy.policy.PolicyOverrideService(
                customCatalogProvider, overrideRepo, new PolicyLoader(), customJdbi, JSON_MAPPER,
                Clock.fixed(NOW, ZoneOffset.UTC));
        ContactSettingsService customSettings = StateWebhookFixtures.contactSettingsService(
                customJdbi.onDemand(ChatSettingsRepository.class),
                customResolver,
                customOverrideService,
                customJdbi,
                JSON_MAPPER,
                Clock.fixed(NOW, ZoneOffset.UTC));
        customSettings.updateSettings(40L, List.of("friend"), PolicyMode.OBSERVE_ONLY, false, null, false, "test");
        customSettings.updateSettings(41L, List.of("nosend"), null, false, null, false, "test");

        EffectiveModeResolver resolver = new EffectiveModeResolver(
                directiveRepository, Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMinutes(30));
        ContactControlService service = MissionFixtures.contactControlServiceBuilder()
                .contactSettingsService(customSettings)
                .policyResolver(customResolver)
                .effectiveModeResolver(resolver)
                .mediaArtifactRepository(mediaArtifactRepository)
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .build();

        ContactControlService.ContactSummary contact40 = service.getContact(40L);
        assertThat(contact40.policyMode()).isEqualTo("observe_only");
        assertThat(contact40.effectiveMode()).isEqualTo("autonomous");
        assertThat(contact40.temporaryAutonomyActive()).isTrue();

        List<ContactControlService.McpContactSummary> mcpRows =
                service.listContactsForMcp(null, null, "observe_only", false, false);
        assertThat(mcpRows).extracting(ContactControlService.McpContactSummary::chatId).containsExactly(40L, 41L);
        assertThat(mcpRows.get(0).policyMode()).isEqualTo("observe_only");
        assertThat(mcpRows.get(0).effectiveMode()).isEqualTo("autonomous");
        assertThat(mcpRows.get(0).temporaryAutonomyActive()).isTrue();
        assertThat(mcpRows.get(0).temporaryAutonomyEligible()).isTrue();
        assertThat(mcpRows.get(1).policyMode()).isEqualTo("observe_only");
        assertThat(mcpRows.get(1).effectiveMode()).isEqualTo("observe_only");
        assertThat(mcpRows.get(1).temporaryAutonomyActive()).isFalse();
        assertThat(mcpRows.get(1).temporaryAutonomyEligible()).isFalse();
    }
}
