package com.impatient0.envoy.honcho;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.impatient0.envoy.mcp.InboxDialogSummary;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.state.HonchoWatermark;
import com.impatient0.envoy.state.HonchoWatermarkRepository;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.testsupport.HonchoFixtures;
import com.impatient0.envoy.testsupport.McpFixtures;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

// Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
// WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PassiveHonchoSyncServiceIntegrationTest {

    @TempDir
    static Path tempDir;

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void registerDatasource(DynamicPropertyRegistry registry) {
        Path dbFile = tempDir.resolve("passive-honcho-sync.db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + dbFile.toAbsolutePath());
    }

    @Autowired
    private PolicyResolver policyResolver;

    @Autowired
    private ChatSettingsRepository chatSettingsRepository;

    @Autowired
    private PolicyOverrideService policyOverrideService;

    @Autowired
    private org.jdbi.v3.core.Jdbi jdbi;

    @Autowired
    private HonchoWatermarkRepository watermarkRepository;

    @Autowired
    private MediaArtifactRepository mediaArtifactRepository;

    @Autowired
    private JsonMapper jsonMapper;

    private FakeReadOnlyClient fakeTgCadence;
    private MutableClock clock;
    private ContactSettingsService contactSettingsService;
    private PassiveHonchoSyncService syncService;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        stubBaselineHonchoEndpoints();

        fakeTgCadence = new FakeReadOnlyClient();
        clock = new MutableClock(Instant.parse("2026-11-28T12:00:00Z"));
        contactSettingsService = StateWebhookFixtures.contactSettingsService(
                chatSettingsRepository, policyResolver, policyOverrideService, jdbi, jsonMapper, clock);

        HonchoProperties props = new HonchoProperties();
        props.setEnabled(true);
        props.setBaseUrl(wireMock.baseUrl());
        props.setWorkspaceId("envoy");
        props.setOwnerPeerId("owner");
        props.setEnvoyPeerId("envoy_proxy");
        props.setInboxPageLimit(2);
        props.setReadChatPageLimit(150);

        HonchoPeerIdResolver idResolver = new HonchoPeerIdResolver();
        HonchoMessageMapper mapper = new HonchoMessageMapper(props, idResolver);
        HttpHonchoClient honchoClient = HonchoFixtures.httpHonchoClient(
                HttpClient.newHttpClient(), jsonMapper, wireMock.baseUrl(), null, Duration.ofSeconds(5));

        syncService = new PassiveHonchoSyncService(
                fakeTgCadence,
                policyResolver,
                watermarkRepository,
                mediaArtifactRepository,
                honchoClient,
                idResolver,
                mapper,
                props,
                contactSettingsService,
                clock);
    }

    @Test
    void syncsIncrementallyAcrossCursorsChunksSoftDeletesAndMediaArtifactsIdempotently() {
        // ADR 0006 §2, §5: Contact tags/overrides/external_peer_id and pause state live in Envoy ContactSettingsService.
        contactSettingsService.updateSettings(101L, List.of("friend"), null, true, "alice_ext", false);
        contactSettingsService.pauseChat(101L, "manual_pause");
        contactSettingsService.updateSettings(102L, List.of(), null, true, null, true);
        contactSettingsService.updateSettings(103L, List.of("friend"), PolicyMode.IGNORE, false, "ignored_peer", false);
        contactSettingsService.updateSettings(104L, List.of("friend", "no_honcho"), null, true, "muted_peer", false);

        // Dialog 101 (friend -> honcho_sync=true, plus lastHumanMessageAt > pausedAt auto-unpauses chat 101!)
        // Dialog 102 (untagged -> honcho_sync=false)
        // Dialog 103 (mode_override=ignore)
        // Dialog 104 (friend + no_honcho -> honcho_sync=false)
        fakeTgCadence.inboxPages.add(new InboxStatusResponse(
                "offline",
                false,
                null,
                List.of(
                        dialog(101L, clock.instant().plusSeconds(30).getEpochSecond()),
                        dialog(102L, null)),
                "cursor-page-2"));
        fakeTgCadence.inboxPages.add(new InboxStatusResponse(
                "offline",
                false,
                null,
                List.of(
                        dialog(103L, null),
                        dialog(104L, null)),
                null));

        Instant artifactNow = Instant.parse("2026-11-28T11:50:00Z");
        mediaArtifactRepository.upsert(new MediaArtifact(
                101L, 5L, "voice", "audio/ogg", 2048L, 8.0,
                "Let's grab coffee tomorrow", "friendly", "Voice note about coffee", null, "whisper", artifactNow, artifactNow));

        List<MessageRecord> allChat101Messages = new ArrayList<>();
        for (long id = 1; id <= 211; id++) {
            if (id == 5L) {
                allChat101Messages.add(new MessageRecord(
                        101L, id, 101L, false, "peer", null, "voice",
                        McpFixtures.mediaMetadata(8.0, null, "audio/ogg", null, 2048L),
                        null, 1732560000L + id, null, null, List.of(), 1732560000L + id));
            } else if (id == 105L || id == 211L) {
                // Soft-deleted rows must be skipped from upload while watermark still advances past 211.
                allChat101Messages.add(new MessageRecord(
                        101L, id, 101L, false, "peer", "deleted text " + id, null, null,
                        null, 1732560000L + id, null, 1732569999L, List.of(), 1732560000L + id));
            } else if (id % 3 == 0) {
                allChat101Messages.add(msg(101L, id, true, "daemon", "daemon reply #" + id));
            } else if (id % 2 == 0) {
                allChat101Messages.add(msg(101L, id, true, "human", "manual reply #" + id));
            } else {
                allChat101Messages.add(msg(101L, id, false, "peer", "peer msg #" + id));
            }
        }
        fakeTgCadence.chatMessages.put(101L, allChat101Messages);

        PassiveHonchoSyncService.SyncResult first = syncService.syncOnce();

        assertThat(first.dialogsInspected()).isEqualTo(4);
        assertThat(first.dialogsSynced()).isEqualTo(1);
        assertThat(first.messagesUploaded()).isEqualTo(209);
        assertThat(first.failedDialogs()).isZero();
        assertThat(fakeTgCadence.readChatCallsFor(102L)).isZero();
        assertThat(fakeTgCadence.readChatCallsFor(103L)).isZero();
        assertThat(fakeTgCadence.readChatCallsFor(104L)).isZero();

        HonchoWatermark watermark = watermarkRepository.findByChatId(101L).orElseThrow();
        assertThat(watermark.honchoPeerId()).isEqualTo("alice_ext");
        assertThat(watermark.honchoSessionId()).isEqualTo("tg_dm_101");
        assertThat(watermark.lastSyncedMsgId()).isEqualTo(211L);
        assertThat(contactSettingsService.getOrDefault(101L).autonomyPaused()).isFalse();

        // Verify 3-peer topology, per-chat scope enrollment (never shared scopes), and batching (150-page -> 100+49, then 60).
        wireMock.verify(postRequestedFor(urlEqualTo("/v3/workspaces/envoy/scopes"))
                .withRequestBody(matchingJsonPath("$.id", equalTo("tg_dm_101"))));
        wireMock.verify(postRequestedFor(urlEqualTo("/v3/workspaces/envoy/scopes/tg_dm_101/sessions"))
                .withRequestBody(matchingJsonPath("$.session_ids[0]", equalTo("tg_dm_101"))));
        wireMock.verify(putRequestedFor(urlEqualTo("/v3/workspaces/envoy/sessions/tg_dm_101/peers/envoy_proxy/config"))
                .withRequestBody(matchingJsonPath("$.observe_me", equalTo("false")))
                .withRequestBody(matchingJsonPath("$.observe_others", equalTo("true"))));
        wireMock.verify(postRequestedFor(urlEqualTo("/v3/workspaces/envoy/sessions/tg_dm_101/messages"))
                .withRequestBody(matchingJsonPath("$.messages[?(@.peer_id == 'envoy_proxy' && @.metadata.acting_for == 'owner')]")));
        wireMock.verify(postRequestedFor(urlEqualTo("/v3/workspaces/envoy/sessions/tg_dm_101/messages"))
                .withRequestBody(matchingJsonPath("$.messages[?(@.content =~ /(?s).*Let's grab coffee tomorrow.*/)]")));

        // Second poll with no new messages sends `since = 12:00:00Z` and uploads 0 messages.
        clock.advanceSeconds(60);
        fakeTgCadence.inboxPages.clear();
        fakeTgCadence.inboxPages.add(new InboxStatusResponse(
                "offline", false, null, List.of(dialog(101L, null)), null));

        PassiveHonchoSyncService.SyncResult second = syncService.syncOnce();
        assertThat(second.messagesUploaded()).isZero();
        assertThat(fakeTgCadence.recordedQueries.getLast().since()).isEqualTo(Instant.parse("2026-11-28T12:00:00Z").getEpochSecond());

        // Add message 212 later and confirm incremental sync picks up only msg_id=212 after 211.
        allChat101Messages.add(msg(101L, 212L, false, "peer", "follow up #212"));
        clock.advanceSeconds(60);
        PassiveHonchoSyncService.SyncResult third = syncService.syncOnce();
        assertThat(third.messagesUploaded()).isEqualTo(1);
        assertThat(watermarkRepository.findByChatId(101L).orElseThrow().lastSyncedMsgId()).isEqualTo(212L);
    }

    @Test
    void preservesLastSuccessfulBatchWatermarkAndSinceTimestampOnPartialFailure() {
        contactSettingsService.updateSettings(505L, List.of("colleague"), null, true, null, true);
        fakeTgCadence.inboxPages.add(new InboxStatusResponse(
                "offline",
                false,
                null,
                List.of(dialog(505L, null)),
                null));

        List<MessageRecord> msgs = new ArrayList<>();
        for (long id = 1; id <= 120; id++) {
            msgs.add(msg(505L, id, false, "peer", "work item #" + id));
        }
        fakeTgCadence.chatMessages.put(505L, msgs);

        // Fail the 2nd batch (messages 101..120) with 503, then succeed on retry.
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/sessions/tg_dm_505/messages"))
                .inScenario("batch-fail")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(201).withBody("[]"))
                .willSetStateTo("SECOND_FAILS"));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/sessions/tg_dm_505/messages"))
                .inScenario("batch-fail")
                .whenScenarioStateIs("SECOND_FAILS")
                .willReturn(aResponse().withStatus(503).withBody("temporary failure"))
                .willSetStateTo("RECOVERED"));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/sessions/tg_dm_505/messages"))
                .inScenario("batch-fail")
                .whenScenarioStateIs("RECOVERED")
                .willReturn(aResponse().withStatus(201).withBody("[]")));

        PassiveHonchoSyncService.SyncResult first = syncService.syncOnce();
        assertThat(first.failedDialogs()).isEqualTo(1);
        assertThat(first.messagesUploaded()).isEqualTo(100);
        // Watermark persisted at batch 1 (msg 100), NOT 120!
        assertThat(watermarkRepository.findByChatId(505L).orElseThrow().lastSyncedMsgId()).isEqualTo(100L);

        // Next sync must keep since=null (since first sweep had a failure) and resume from msg 101..120 (20 messages).
        clock.advanceSeconds(30);
        PassiveHonchoSyncService.SyncResult retry = syncService.syncOnce();
        assertThat(retry.failedDialogs()).isZero();
        assertThat(retry.messagesUploaded()).isEqualTo(20);
        assertThat(fakeTgCadence.recordedQueries.getLast().since()).isNull();
        assertThat(watermarkRepository.findByChatId(505L).orElseThrow().lastSyncedMsgId()).isEqualTo(120L);
    }

    private static void stubBaselineHonchoEndpoints() {
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces"))
                .willReturn(aResponse().withStatus(200).withBody("{\"id\":\"envoy\",\"metadata\":{}}")));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers"))
                .willReturn(aResponse().withStatus(200).withBody("{\"id\":\"peer\",\"workspace_id\":\"envoy\",\"metadata\":{}}")));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/scopes"))
                .willReturn(aResponse().withStatus(200).withBody("{\"id\":\"scope\",\"workspace_id\":\"envoy\"}")));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/sessions"))
                .willReturn(aResponse().withStatus(200).withBody("{\"id\":\"session\",\"workspace_id\":\"envoy\",\"metadata\":{}}")));
        wireMock.stubFor(post(urlMatching("/v3/workspaces/envoy/sessions/.+/peers"))
                .willReturn(aResponse().withStatus(200).withBody("{\"id\":\"session\",\"workspace_id\":\"envoy\",\"metadata\":{}}")));
        wireMock.stubFor(put(urlMatching("/v3/workspaces/envoy/sessions/.+/peers/.+/config"))
                .willReturn(aResponse().withStatus(204)));
        wireMock.stubFor(post(urlMatching("/v3/workspaces/envoy/scopes/.+/sessions"))
                .willReturn(aResponse().withStatus(204)));
        wireMock.stubFor(post(urlMatching("/v3/workspaces/envoy/sessions/.+/messages"))
                .willReturn(aResponse().withStatus(201).withBody("[]")));
    }

    private static InboxDialogSummary dialog(long chatId, Long lastHumanMessageAt) {
        return McpFixtures.inboxDialogSummary(
                chatId, "Peer " + chatId, null, "offline", null, false, 0,
                false, false, lastHumanMessageAt, 1732560000L, false, "peer", null);
    }

    private static MessageRecord msg(long chatId, long msgId, boolean outgoing, String origin, String text) {
        return new MessageRecord(
                chatId, msgId, outgoing ? 1L : chatId, outgoing, origin, text,
                null, null, null, 1732560000L + msgId, null, null, List.of(), 1732560000L + msgId);
    }

    private static final class FakeReadOnlyClient implements TgCadenceReadOnlyOperations {
        final List<InboxStatusResponse> inboxPages = new ArrayList<>();
        final List<InboxStatusQuery> recordedQueries = new ArrayList<>();
        final Map<Long, List<MessageRecord>> chatMessages = new LinkedHashMap<>();
        final Map<Long, Integer> readCalls = new LinkedHashMap<>();

        @Override
        public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
            recordedQueries.add(query);
            if (inboxPages.isEmpty()) {
                return new InboxStatusResponse("offline", false, null, List.of(), null);
            }
            if (query.cursor() == null) {
                return inboxPages.getFirst();
            }
            for (int i = 0; i < inboxPages.size() - 1; i++) {
                if (query.cursor().equals(inboxPages.get(i).nextCursor())) {
                    return inboxPages.get(i + 1);
                }
            }
            return new InboxStatusResponse("offline", false, null, List.of(), null);
        }

        @Override
        public ReadChatResponse readChat(long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            readCalls.merge(chatId, 1, Integer::sum);
            long floor = afterMsgId == null ? 0L : afterMsgId;
            int pageLimit = limit == null ? 100 : limit;
            List<MessageRecord> all = chatMessages.getOrDefault(chatId, List.of()).stream()
                    .filter(m -> m.msgId() > floor)
                    .toList();
            boolean hasMore = all.size() > pageLimit;
            List<MessageRecord> slice = hasMore ? all.subList(0, pageLimit) : all;
            Long nextAfter = hasMore ? slice.getLast().msgId() : null;
            return McpFixtures.readChatResponse(
                    chatId, "Peer " + chatId, null, "offline", null, false, 0, false,
                    null, null, slice, hasMore, null, nextAfter);
        }

        int readChatCallsFor(long chatId) {
            return readCalls.getOrDefault(chatId, 0);
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong epochSeconds;

        MutableClock(Instant initial) {
            this.epochSeconds = new AtomicLong(initial.getEpochSecond());
        }

        void advanceSeconds(long delta) {
            epochSeconds.addAndGet(delta);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochSecond(epochSeconds.get());
        }
    }
}
