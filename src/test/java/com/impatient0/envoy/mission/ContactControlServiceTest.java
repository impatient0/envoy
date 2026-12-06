package com.impatient0.envoy.mission;

import static org.assertj.core.api.Assertions.assertThat;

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
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.StateConfiguration;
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
        ChatSettingsRepository repo = stateConfig.chatSettingsRepository(jdbi);
        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        policyResolver = new PolicyResolver(catalog);
        contactSettingsService = new ContactSettingsService(
                repo, policyResolver, JSON_MAPPER, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void paginatesInboxDialogsAndPreservesPausedChatWhenHumanMessagePredatesPause() {
        contactSettingsService.updateSettings(10L, List.of("friend"), null, false, null, false);
        contactSettingsService.pauseChat(10L, "manual hold");

        TgCadenceReadOnlyOperations paginatedRo = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                if (query.cursor() == null) {
                    return new InboxStatusResponse(
                            "offline",
                            false,
                            null,
                            List.of(new InboxDialogSummary(
                                    10L, "Alice", "alice", "offline", null, false, 4,
                                    false, false, NOW.minusSeconds(30).getEpochSecond(), null, null, null, null)),
                            "page-2");
                }
                return new InboxStatusResponse(
                        "offline",
                        false,
                        null,
                        List.of(new InboxDialogSummary(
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

        ContactControlService service = new ContactControlService(
                contactSettingsService, policyResolver, paginatedRo, null, null);
        List<ContactControlService.ContactSummary> contacts = service.listContacts(null, null, false, true);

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
                new TgCadenceMcpProperties("http://127.0.0.1:8765", "", "", Duration.ofSeconds(1), Duration.ofSeconds(1)),
                JSON_MAPPER) {
            @Override
            public CancelOutboundJobsResponse cancelOutboundJobs(long chatId, String reason) {
                throw new IllegalStateException("tg-cadence unreachable");
            }

            @Override
            public MintedDialogTokenResponse mintDialogToken(long chatId, String mode, Integer ttlSec) {
                throw new UnsupportedOperationException();
            }
        };

        ContactControlService service = new ContactControlService(
                contactSettingsService,
                policyResolver,
                null,
                cancelledTimerChats::add,
                failingControlClient);

        ContactControlService.ContactSummary paused = service.pauseChat(501L, "escalated");
        assertThat(paused.autonomyPaused()).isTrue();
        assertThat(paused.autonomyPausedReason()).isEqualTo("escalated");
        assertThat(cancelledTimerChats).containsExactly(501L);
    }

    @Test
    void enrichMetadataPopulatesConfiguredListGetContactAndPauseResumeWithGracefulFallback() {
        contactSettingsService.updateSettings(10L, List.of("friend"), null, false, null, false);
        contactSettingsService.pauseChat(10L, "manual hold");

        TgCadenceReadOnlyOperations ro = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                return new InboxStatusResponse(
                        "offline",
                        false,
                        null,
                        List.of(
                                new InboxDialogSummary(
                                        10L, "Alice", "alice", "offline", null, false, 3,
                                        false, false, null, null, null, null, null),
                                new InboxDialogSummary(
                                        20L, "Bob", "bob", "offline", null, false, 1,
                                        false, false, null, null, null, null, null)),
                        null);
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                assertThat(limit).isEqualTo(1);
                return new ReadChatResponse(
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

        ContactControlService service = new ContactControlService(
                contactSettingsService, policyResolver, ro, null, null);

        // Configured-only list with enrichMetadata=true populates display_name without pulling in unconfigured 20L
        List<ContactControlService.ContactSummary> enrichedList =
                service.listContacts(null, null, false, false, true);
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
        ContactControlService degraded = new ContactControlService(
                contactSettingsService, policyResolver, failingRo, null, null);
        List<ContactControlService.ContactSummary> degradedList =
                degraded.listContacts(null, null, false, false, true);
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
                new TgCadenceMcpProperties("http://127.0.0.1:8765", "", "", Duration.ofSeconds(1), Duration.ofSeconds(1)),
                JSON_MAPPER) {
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
                new com.impatient0.envoy.runner.DialogActorCoordinator(ctx -> {
                    turnStarted.countDown();
                    try {
                        Thread.sleep(5_000);
                        lateSendAttempted.incrementAndGet();
                    } catch (InterruptedException ex) {
                        turnInterrupted.countDown();
                        throw ex;
                    }
                })) {
            coordinator.submit(new com.impatient0.envoy.runner.DialogTurnTrigger.ProactiveWakeTrigger(
                    0L, 601L, "mission", null, "http://127.0.0.1:8765/mcp/dialog", null, null));
            assertThat(turnStarted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(coordinator.isRunning(601L)).isTrue();

            ContactControlService service = new ContactControlService(
                    contactSettingsService,
                    policyResolver,
                    null,
                    null,
                    cancelledTimerChats::add,
                    coordinator::cancelChat,
                    controlClient);

            ContactControlService.ContactSummary paused = service.pauseChat(601L, "operator_pause");
            assertThat(paused.autonomyPaused()).isTrue();
            assertThat(turnInterrupted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(lateSendAttempted.get()).isZero();
            assertThat(cancelledTimerChats).containsExactly(601L);
            assertThat(cancelledOutboundReasons).containsExactly("601:operator_pause");
        }
    }
}
