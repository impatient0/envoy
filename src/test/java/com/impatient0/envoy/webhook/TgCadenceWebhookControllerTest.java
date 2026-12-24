package com.impatient0.envoy.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.runner.TurnHandler;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@WebMvcTest(TgCadenceWebhookController.class)
@Import({WebhookConfiguration.class, TgCadenceWebhookControllerTest.TestSupportConfig.class})
@TestPropertySource(properties = {
        "envoy.webhook.secret=test-webhook-secret",
        "envoy.webhook.replay-window=300s",
        "envoy.webhook.burst-settle.base-min=500ms",
        "envoy.webhook.burst-settle.base-max=500ms",
        "envoy.webhook.burst-settle.typing-extend=1500ms",
        "envoy.webhook.burst-settle.max-wait=4000ms"
})
class TgCadenceWebhookControllerTest {

    private static final Instant NOW = Instant.ofEpochSecond(1_732_560_000L);
    private static final String SECRET = "test-webhook-secret";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private BlockingQueue<DialogTurnContext> receivedTurns;

    @Autowired
    private IncomingBurstSettler burstSettler;

    @Autowired
    private ConnectorActivityCache connectorActivityCache;

    @Autowired
    private LiveMonitorEventBus liveMonitorEventBus;

    @TestConfiguration
    static class TestSupportConfig {

        @Bean
        LiveMonitorEventBus liveMonitorEventBus() {
            return new LiveMonitorEventBus();
        }

        @Bean
        @Primary
        Clock testClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }

        @Bean
        BlockingQueue<DialogTurnContext> receivedTurns() {
            return new LinkedBlockingQueue<>();
        }

        @Bean
        CountDownLatch turnGate() {
            return new CountDownLatch(1);
        }

        @Bean
        TurnHandler recordingBlockingTurnHandler(
                BlockingQueue<DialogTurnContext> receivedTurns, CountDownLatch turnGate) {
            return context -> {
                receivedTurns.add(context);
                // Block briefly to prove POST /webhooks/tg-cadence returns 202 before turn finishes.
                turnGate.await(5, TimeUnit.SECONDS);
            };
        }

        @Bean
        DialogActorCoordinator dialogActorCoordinator(TurnHandler turnHandler) {
            return new DialogActorCoordinator(turnHandler, Duration.ofSeconds(2));
        }

        @Bean
        IncomingBurstDispatcher incomingBurstDispatcher(DialogActorCoordinator coordinator) {
            return coordinator::submit;
        }

        @Bean
        PolicyCatalogProvider policyCatalogProvider() {
            return PolicyCatalogProvider.staticCatalog(
                    new PolicyLoader().load(Path.of("config/policies.yaml")));
        }

        @Bean
        ContactSettingsService contactSettingsService() {
            return StateWebhookFixtures.permissiveContactSettingsService();
        }

        @Bean
        EffectiveModeResolver effectiveModeResolver(Clock clock) {
            return new EffectiveModeResolver(mock(DirectiveRepository.class), clock, Duration.ofMinutes(30));
        }

        @Bean
        ComposingHoldRegistry composingHoldRegistry(Clock clock, LiveMonitorEventBus bus) {
            return StateWebhookFixtures.composingHoldRegistry(Duration.ofSeconds(30), clock, bus);
        }
    }

    @Autowired
    private CountDownLatch turnGate;

    @Test
    void acceptsValidSignedPeerMessageImmediatelyAndSettlesIntoTurn() throws Exception {
        String rawJson = """
                {
                  "event": "peer_message",
                  "chat_id": 123456,
                  "display_name": "Alice",
                  "username": "alice_tg",
                  "unread_count": 2,
                  "daemon_in_chat": true,
                  "last_daemon_in_chat_at": 1732559900,
                  "message": {
                    "msg_id": 901,
                    "text": "hey!",
                    "reply_to_msg_id": null,
                    "media_type": "voice",
                    "media_meta": {
                      "duration_sec": 12.5,
                      "mime_type": "audio/ogg",
                      "size_bytes": 42000
                    },
                    "timestamp": "2026-11-25T18:00:00Z",
                    "edited": false,
                    "previous_text": null
                  },
                  "aborted_draft": {
                    "job_id": "job-1",
                    "status": "aborted_new_message",
                    "sent_bubbles": ["yo"],
                    "unsent_bubbles": ["what's up"]
                  }
                }
                """;
        byte[] body = rawJson.getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(NOW.getEpochSecond());
        String sig = WebhookSignatureVerifier.computeV2SignatureHex(SECRET, ts, body);

        try {
            mockMvc.perform(post("/webhooks/tg-cadence")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header(WebhookSignatureVerifier.TIMESTAMP_HEADER, ts)
                            .header(WebhookSignatureVerifier.SIGNATURE_V2_HEADER, sig)
                            .content(body))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.status").value("accepted"))
                    .andExpect(jsonPath("$.chat_id").value(123456));

            DialogTurnContext ctx = receivedTurns.poll(3, TimeUnit.SECONDS);
            assertThat(ctx).isNotNull();
            assertThat(ctx.chatId()).isEqualTo(123456L);
            IncomingBurstWebhookPayload payload = ctx.latestBurst();
            assertThat(payload.event()).isEqualTo("peer_message");
            assertThat(payload.displayName()).isEqualTo("Alice");
            assertThat(payload.username()).isEqualTo("alice_tg");
            assertThat(payload.unreadCount()).isEqualTo(2);
            assertThat(payload.daemonInChat()).isTrue();
            assertThat(payload.lastDaemonInChatAt()).isEqualTo(1_732_559_900L);
            assertThat(payload.burstMessages()).hasSize(1);
            assertThat(payload.burstMessages().getFirst().mediaMeta().durationSec()).isEqualTo(12.5);
            assertThat(payload.abortedDraft().unsentBubbles()).containsExactly("what's up");
        } finally {
            turnGate.countDown();
        }
    }

    @Test
    void acceptsValidPeerTypingAndHumanTakeoverEventsAndCancelsUnsettledBuffer() throws Exception {
        String ts = String.valueOf(NOW.getEpochSecond());

        byte[] peerMsg = """
                {
                  "event": "peer_message",
                  "chat_id": 777,
                  "display_name": "Charlie",
                  "unread_count": 1,
                  "message": {
                    "msg_id": 11,
                    "text": "ping",
                    "timestamp": "2026-11-25T18:00:00Z",
                    "edited": false
                  }
                }
                """.getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(post("/webhooks/tg-cadence")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(WebhookSignatureVerifier.TIMESTAMP_HEADER, ts)
                        .header(WebhookSignatureVerifier.SIGNATURE_V2_HEADER,
                                WebhookSignatureVerifier.computeV2SignatureHex(SECRET, ts, peerMsg))
                        .content(peerMsg))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.chat_id").value(777));

        byte[] peerTyping = """
                {
                  "event": "peer_typing",
                  "chat_id": 777,
                  "typing": true,
                  "expires_in_sec": 6.0
                }
                """.getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(post("/webhooks/tg-cadence")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(WebhookSignatureVerifier.TIMESTAMP_HEADER, ts)
                        .header(WebhookSignatureVerifier.SIGNATURE_V2_HEADER,
                                WebhookSignatureVerifier.computeV2SignatureHex(SECRET, ts, peerTyping))
                        .content(peerTyping))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.chat_id").value(777));

        assertThat(burstSettler.typingExpiresAt(777L)).isEqualTo(NOW.plusSeconds(6));
        // Wait past base-max (500ms) while remaining well under typing-extend (1500ms) to prove
        // peer_typing extended the settle window before human_takeover cancels it.
        assertThat(receivedTurns.poll(600, TimeUnit.MILLISECONDS)).isNull();

        byte[] takeover = """
                {
                  "event": "human_takeover",
                  "chat_id": 777,
                  "trigger_reason": "outgoing_message",
                  "last_human_activity_at": 1732560000
                }
                """.getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(post("/webhooks/tg-cadence")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(WebhookSignatureVerifier.TIMESTAMP_HEADER, ts)
                        .header(WebhookSignatureVerifier.SIGNATURE_V2_HEADER,
                                WebhookSignatureVerifier.computeV2SignatureHex(SECRET, ts, takeover))
                        .content(takeover))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.chat_id").value(777));

        assertThat(burstSettler.typingExpiresAt(777L)).isNull();
        // Total elapsed > typing-extend (1500ms), proving human_takeover cancelled the unsettled buffer.
        assertThat(receivedTurns.poll(1100, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void rejectsInvalidSignatureOrExpiredTimestampWith401() throws Exception {
        byte[] body = "{\"event\":\"peer_typing\",\"chat_id\":1,\"typing\":true,\"expires_in_sec\":6.0}"
                .getBytes(StandardCharsets.UTF_8);
        String expiredTs = String.valueOf(NOW.getEpochSecond() - 600);
        String validSigForExpiredTs = WebhookSignatureVerifier.computeV2SignatureHex(SECRET, expiredTs, body);

        mockMvc.perform(post("/webhooks/tg-cadence")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(WebhookSignatureVerifier.TIMESTAMP_HEADER, expiredTs)
                        .header(WebhookSignatureVerifier.SIGNATURE_V2_HEADER, validSigForExpiredTs)
                        .content(body))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/webhooks/tg-cadence")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(WebhookSignatureVerifier.TIMESTAMP_HEADER, String.valueOf(NOW.getEpochSecond()))
                        .header(WebhookSignatureVerifier.SIGNATURE_V2_HEADER, "0".repeat(64))
                        .content(body))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsMalformedJsonLegacyIncomingBurstAndInvalidFieldsWith400() throws Exception {
        String ts = String.valueOf(NOW.getEpochSecond());

        byte[] malformed = "{not-json".getBytes(StandardCharsets.UTF_8);
        postSigned(ts, malformed).andExpect(status().isBadRequest());

        byte[] legacyBurst = """
                {
                  "event": "incoming_burst",
                  "chat_id": 123,
                  "display_name": "Bob",
                  "allow_write": true,
                  "typing_patience": 0.5,
                  "unread_count": 1,
                  "dialog_mcp_url": "http://tg-cadence:8765/mcp/dialog",
                  "dialog_mcp_token": "tok"
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, legacyBurst).andExpect(status().isBadRequest());

        byte[] unknownEvent = """
                {
                  "event": "something_else",
                  "chat_id": 123
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, unknownEvent).andExpect(status().isBadRequest());

        // peer_message missing message object / invalid unread_count
        byte[] missingMsg = """
                {
                  "event": "peer_message",
                  "chat_id": 123,
                  "display_name": "Bob",
                  "unread_count": 1
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, missingMsg).andExpect(status().isBadRequest());

        byte[] nonBoolDaemonInChat = """
                {
                  "event": "peer_message",
                  "chat_id": 123,
                  "display_name": "Bob",
                  "unread_count": 1,
                  "daemon_in_chat": "yes",
                  "message": { "msg_id": 1, "text": "hi" }
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, nonBoolDaemonInChat).andExpect(status().isBadRequest());

        // peer_typing with non-boolean typing or negative expires_in_sec
        byte[] nonBoolTyping = """
                {
                  "event": "peer_typing",
                  "chat_id": 123,
                  "typing": "true",
                  "expires_in_sec": 6.0
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, nonBoolTyping).andExpect(status().isBadRequest());

        byte[] negativeExpiry = """
                {
                  "event": "peer_typing",
                  "chat_id": 123,
                  "typing": true,
                  "expires_in_sec": -1.0
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, negativeExpiry).andExpect(status().isBadRequest());

        // human_takeover missing last_human_activity_at or blank trigger_reason
        byte[] missingHumanTs = """
                {
                  "event": "human_takeover",
                  "chat_id": 123,
                  "trigger_reason": "outgoing_message"
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, missingHumanTs).andExpect(status().isBadRequest());

        byte[] blankTriggerReason = """
                {
                  "event": "human_takeover",
                  "chat_id": 123,
                  "trigger_reason": "  ",
                  "last_human_activity_at": 1732560000
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, blankTriggerReason).andExpect(status().isBadRequest());

        // Cadence Protocol v1.6 §3.3: human_takeover_until must be a non-negative integer when non-null.
        byte[] negativeTakeoverUntil = """
                {
                  "event": "human_takeover",
                  "chat_id": 123,
                  "trigger_reason": "draft",
                  "last_human_activity_at": 1732560000,
                  "human_takeover_until": -1
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, negativeTakeoverUntil).andExpect(status().isBadRequest());

        byte[] stringTakeoverUntil = """
                {
                  "event": "human_takeover",
                  "chat_id": 123,
                  "trigger_reason": "draft",
                  "last_human_activity_at": 1732560000,
                  "human_takeover_until": "1732560005"
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, stringTakeoverUntil).andExpect(status().isBadRequest());

        byte[] floatTakeoverUntil = """
                {
                  "event": "human_takeover",
                  "chat_id": 123,
                  "trigger_reason": "draft",
                  "last_human_activity_at": 1732560000,
                  "human_takeover_until": 1732560005.5
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, floatTakeoverUntil).andExpect(status().isBadRequest());
    }

    @Test
    void acceptsDraftHumanTakeoverWithOptionalHumanTakeoverUntil() throws Exception {
        String ts = String.valueOf(NOW.getEpochSecond());
        long untilEpoch = NOW.plusSeconds(5).getEpochSecond();

        byte[] draftTakeover = """
                {
                  "event": "human_takeover",
                  "chat_id": 911,
                  "trigger_reason": "draft",
                  "last_human_activity_at": %d,
                  "human_takeover_until": %d
                }
                """.formatted(NOW.getEpochSecond(), untilEpoch).getBytes(StandardCharsets.UTF_8);
        postSigned(ts, draftTakeover)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("accepted"))
                .andExpect(jsonPath("$.chat_id").value(911));

        ConnectorActivityCache.CachedConnectorState cached =
                connectorActivityCache.findByChatId(911L).orElseThrow();
        assertThat(cached.humanActiveInChatRecently()).isTrue();
        assertThat(cached.humanTakeoverUntil()).isEqualTo(untilEpoch);
        assertThat(connectorActivityCache.activeMechanicalTakeoverUntil(911L, NOW))
                .contains(Instant.ofEpochSecond(untilEpoch));

        byte[] nullTakeoverUntil = """
                {
                  "event": "human_takeover",
                  "chat_id": 912,
                  "trigger_reason": "read_receipt",
                  "last_human_activity_at": %d,
                  "human_takeover_until": null
                }
                """.formatted(NOW.getEpochSecond()).getBytes(StandardCharsets.UTF_8);
        postSigned(ts, nullTakeoverUntil)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.chat_id").value(912));

        ConnectorActivityCache.CachedConnectorState cachedNull =
                connectorActivityCache.findByChatId(912L).orElseThrow();
        assertThat(cachedNull.humanActiveInChatRecently()).isTrue();
        assertThat(cachedNull.humanTakeoverUntil()).isNull();
        assertThat(connectorActivityCache.activeMechanicalTakeoverUntil(912L, NOW)).isEmpty();
    }

    @Test
    void acceptsValidDaemonActivityUpdatesCachePublishesSseHintsAndValidatesFields() throws Exception {
        String ts = String.valueOf(NOW.getEpochSecond());
        List<Long> snapshotChats = new CopyOnWriteArrayList<>();
        List<String> messageHints = new CopyOnWriteArrayList<>();
        LiveMonitorEventBus.Listener listener = new LiveMonitorEventBus.Listener() {
            @Override
            public void onSnapshotChanged(long chatId) {
                snapshotChats.add(chatId);
            }

            @Override
            public void onMessagesHint(long chatId, long latestMsgId) {
                messageHints.add(chatId + ":" + latestMsgId);
            }
        };
        liveMonitorEventBus.addListener(listener);
        try {
            byte[] validDaemonActivity = """
                    {
                      "event": "daemon_activity",
                      "chat_id": 555,
                      "daemon_in_chat": true,
                      "daemon_typing": true,
                      "motor_phase": "typing",
                      "viewport_hold_remaining_sec": 18.5,
                      "last_daemon_in_chat_at": 1732560000,
                      "active_outbound_job": {
                        "job_id": "job-555",
                        "chat_id": 555,
                        "job_type": "send_message",
                        "bubbles": [{"text": "sec"}],
                        "mark_read": true,
                        "status": "in_progress",
                        "sent_msg_ids": [],
                        "created_at": 1732559998,
                        "updated_at": 1732560000
                      },
                      "latest_msg_id": 912,
                      "timestamp": 1732560000
                    }
                    """.getBytes(StandardCharsets.UTF_8);

            postSigned(ts, validDaemonActivity)
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.status").value("accepted"))
                    .andExpect(jsonPath("$.chat_id").value(555));

            ConnectorActivityCache.CachedConnectorState cached =
                    connectorActivityCache.findByChatId(555L).orElseThrow();
            assertThat(cached.daemonInChat()).isTrue();
            assertThat(cached.daemonTyping()).isTrue();
            assertThat(cached.motorPhase()).isEqualTo("typing");
            assertThat(cached.viewportHoldRemainingSec()).isEqualTo(18.5);
            assertThat(cached.activeOutboundJob().jobId()).isEqualTo("job-555");
            assertThat(cached.latestMsgId()).isEqualTo(912L);
            assertThat(snapshotChats).contains(555L);
            assertThat(messageHints).containsExactly("555:912");

            // Invalid daemon_activity payloads -> 400
            postSigned(ts, """
                    {
                      "event": "daemon_activity",
                      "chat_id": 555,
                      "daemon_in_chat": "yes",
                      "daemon_typing": false,
                      "motor_phase": "idle",
                      "timestamp": 1732560000
                    }
                    """.getBytes(StandardCharsets.UTF_8)).andExpect(status().isBadRequest());

            postSigned(ts, """
                    {
                      "event": "daemon_activity",
                      "chat_id": 555,
                      "daemon_in_chat": false,
                      "daemon_typing": false,
                      "motor_phase": "  ",
                      "timestamp": 1732560000
                    }
                    """.getBytes(StandardCharsets.UTF_8)).andExpect(status().isBadRequest());

            postSigned(ts, """
                    {
                      "event": "daemon_activity",
                      "chat_id": 555,
                      "daemon_in_chat": true,
                      "daemon_typing": false,
                      "motor_phase": "viewport_hold",
                      "viewport_hold_remaining_sec": -0.5,
                      "timestamp": 1732560000
                    }
                    """.getBytes(StandardCharsets.UTF_8)).andExpect(status().isBadRequest());

            postSigned(ts, """
                    {
                      "event": "daemon_activity",
                      "chat_id": 555,
                      "daemon_in_chat": false,
                      "daemon_typing": false,
                      "motor_phase": "idle",
                      "latest_msg_id": 0,
                      "timestamp": 1732560000
                    }
                    """.getBytes(StandardCharsets.UTF_8)).andExpect(status().isBadRequest());
        } finally {
            liveMonitorEventBus.removeListener(listener);
        }
    }

    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void returns503WhenHandlerIsShuttingDown() throws Exception {
        burstSettler.close();
        String ts = String.valueOf(NOW.getEpochSecond());
        byte[] peerTyping = """
                {
                  "event": "peer_typing",
                  "chat_id": 888,
                  "typing": false,
                  "expires_in_sec": 0.0
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, peerTyping)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("shutting_down"));

        byte[] daemonActivity = """
                {
                  "event": "daemon_activity",
                  "chat_id": 888,
                  "daemon_in_chat": false,
                  "daemon_typing": false,
                  "motor_phase": "idle",
                  "timestamp": 1732560000
                }
                """.getBytes(StandardCharsets.UTF_8);
        postSigned(ts, daemonActivity)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("shutting_down"));
    }

    @Test
    void webhookBurstMessageJsonRoundTripPreservesWireFieldNames() {
        JsonMapper mapper = JsonMapper.builder().build();
        MediaMetadata meta = new MediaMetadata(12.5, "voice.ogg", "audio/ogg", null, 42000L, null, null, false);
        WebhookBurstMessage original = new WebhookBurstMessage(
                901L, "hey!", "voice", meta, 888L, "2026-11-25T18:00:00Z", true, "heyy");

        String json = mapper.writeValueAsString(original);
        JsonNode node = mapper.readTree(json);
        assertThat(node.propertyNames())
                .containsExactlyInAnyOrder(
                        "msg_id",
                        "text",
                        "media_type",
                        "media_meta",
                        "reply_to_msg_id",
                        "timestamp",
                        "edited",
                        "previous_text");
        assertThat(node.get("media_type").stringValue()).isEqualTo("voice");
        assertThat(node.get("reply_to_msg_id").longValue()).isEqualTo(888L);

        WebhookBurstMessage decoded = mapper.readValue(json, WebhookBurstMessage.class);
        assertThat(decoded).isEqualTo(original);
    }

    private org.springframework.test.web.servlet.ResultActions postSigned(String ts, byte[] body)
            throws Exception {
        return mockMvc.perform(post("/webhooks/tg-cadence")
                .contentType(MediaType.APPLICATION_JSON)
                .header(WebhookSignatureVerifier.TIMESTAMP_HEADER, ts)
                .header(WebhookSignatureVerifier.SIGNATURE_V2_HEADER,
                        WebhookSignatureVerifier.computeV2SignatureHex(SECRET, ts, body))
                .content(body));
    }
}
