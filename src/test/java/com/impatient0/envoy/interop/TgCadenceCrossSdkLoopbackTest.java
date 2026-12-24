package com.impatient0.envoy.interop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.DialogMcpClient;
import com.impatient0.envoy.mcp.DialogMcpClientFactory;
import com.impatient0.envoy.mcp.InboxDialogSummary;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.LeaveChatResponse;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.PacingHistoryQuery;
import com.impatient0.envoy.mcp.PacingHistoryResponse;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.SendHumanMessageResponse;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyClient;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.mcp.WritePolicyReason;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.runner.TurnHandler;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * M1.4 Cross-SDK loopback integration test exercising Envoy's real Java MCP SDK client + Spring
 * Boot webhook controller against {@code tg-cadence}'s real Python ASGI {@code MCPServer},
 * {@code Humanizer}, and {@code WebhookDispatcher} over localhost HTTP.
 */
// Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
// WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TgCadenceCrossSdkLoopbackTest {

    private static final String MCP_SECRET = "interop-mcp-secret-at-least-32-bytes-long";
    private static final String WEBHOOK_SECRET = "interop-webhook-secret-v2-hmac";
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    static Path tempDir;

    private static PythonLoopbackHarness harness;

    @BeforeAll
    static void startPythonHarnessIfSiblingPresent() throws Exception {
        Optional<Path> tgCadenceDir = findSiblingTgCadenceRepo();
        Assumptions.assumeTrue(
                tgCadenceDir.isPresent(),
                "Sibling tg-cadence repository with .venv/bin/python not found; skipping M1.4 cross-SDK loopback test");

        Path harnessScript = Path.of("src/test/resources/interop/tg_cadence_loopback_harness.py")
                .toAbsolutePath()
                .normalize();
        assertThat(harnessScript).isRegularFile();

        Path dbPath = tempDir.resolve("tg-cadence-loopback.db");
        harness = PythonLoopbackHarness.start(tgCadenceDir.get(), harnessScript, dbPath);
    }

    @AfterAll
    static void stopPythonHarness() {
        if (harness != null) {
            harness.close();
            harness = null;
        }
    }

    @DynamicPropertySource
    static void registerLoopbackProperties(DynamicPropertyRegistry registry) {
        Path envoyDb = tempDir.resolve("envoy-loopback.db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + envoyDb.toAbsolutePath());
        registry.add("envoy.webhook.secret", () -> WEBHOOK_SECRET);
        registry.add("envoy.webhook.replay-window", () -> "300s");
        registry.add("envoy.webhook.burst-settle.base-min", () -> "250ms");
        registry.add("envoy.webhook.burst-settle.base-max", () -> "300ms");
        registry.add("envoy.webhook.burst-settle.typing-extend", () -> "900ms");
        registry.add("envoy.webhook.burst-settle.max-wait", () -> "2500ms");
        registry.add("envoy.scheduler.enabled", () -> "false");
        registry.add("envoy.tg-cadence.base-url", () -> harness != null ? harness.baseUrl() : "http://127.0.0.1:1");
        registry.add("envoy.tg-cadence.control-token", () -> harness != null ? harness.controlToken() : "");
        registry.add("envoy.tg-cadence.ro-token", () -> harness != null ? harness.roToken() : "");
    }

    @TestConfiguration
    static class CapturingTurnHandlerConfig {
        @Bean
        BlockingQueue<DialogTurnContext> receivedTurns() {
            return new LinkedBlockingQueue<>();
        }

        @Bean
        @Primary
        TurnHandler capturingTurnHandler(BlockingQueue<DialogTurnContext> receivedTurns) {
            return receivedTurns::add;
        }
    }

    @LocalServerPort
    private int envoyPort;

    @Autowired
    private TgCadenceControlClient controlClient;

    @Autowired
    private TgCadenceReadOnlyClient readOnlyClient;

    @Autowired
    private DialogMcpClientFactory dialogMcpClientFactory;

    @Autowired
    private ContactSettingsService contactSettingsService;

    @Autowired
    private ConnectorActivityCache connectorActivityCache;

    @Autowired
    private IncomingBurstSettler incomingBurstSettler;

    @Autowired
    private BlockingQueue<DialogTurnContext> receivedTurns;

    @Test
    void exercisesControlReadOnlyDialogMcpTakeoverAndSignedWebhookRoundTripOverLoopback() throws Exception {
        Assumptions.assumeTrue(harness != null, "Loopback harness not started");

        // ADR 0006 §2, §4: Contact settings and ingress filter policies are owned by Envoy.
        contactSettingsService.updateSettings(101L, List.of("friend"), null, true, "alice_peer", false, "test");
        contactSettingsService.updateSettings(202L, List.of("client"), null, true, "bob_peer", false, "test");
        contactSettingsService.updateSettings(303L, List.of("friend"), null, true, "charlie_peer", false, "test");
        contactSettingsService.updateSettings(505L, List.of("observe"), null, true, null, true, "test");
        contactSettingsService.updateSettings(606L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.pauseChat(606L, "manual_pause");

        // 1. TgCadenceReadOnlyClient (/mcp/ro): get_inbox_status (denylisted 404 omitted, last_human_message_at present) & read_chat
        InboxStatusResponse inbox = readOnlyClient.getInboxStatus(InboxStatusQuery.defaults());
        assertThat(inbox.dialogs()).extracting(InboxDialogSummary::chatId)
                .contains(101L, 202L, 303L)
                .doesNotContain(404L);
        InboxDialogSummary aliceSummary = inbox.dialogs().stream()
                .filter(d -> d.chatId() == 101L)
                .findFirst()
                .orElseThrow();
        assertThat(aliceSummary.displayName()).isEqualTo("Alice");
        assertThat(aliceSummary.unreadCount()).isEqualTo(1);
        assertThat(aliceSummary.lastHumanMessageAt()).isNotNull().isPositive();

        ReadChatResponse roAlice = readOnlyClient.readChat(101L, 30, null, null, null);
        assertThat(roAlice.chatId()).isEqualTo(101L);
        assertThat(roAlice.lastHumanMessageAt()).isNotNull().isPositive();
        assertThat(roAlice.messages()).extracting(MessageRecord::msgId).contains(10L, 11L, 12L);

        // Cold-start unknown chat returns Optional.empty(), seeded chat returns stratified v1.7 StyleProfile bounded by maxCandidates.
        assertThat(readOnlyClient.getStyleProfile(555_555L, null, 3, null, null)).isEmpty();
        StyleProfile aliceStyle = readOnlyClient.getStyleProfile(101L, null, 3, null, null).orElseThrow();
        assertThat(aliceStyle.sampleSizeTurns()).isGreaterThanOrEqualTo(3);
        assertThat(aliceStyle.latestOwnerMsgId()).isNotNull().isPositive();
        assertThat(aliceStyle.metrics()).isNotNull();
        assertThat(aliceStyle.candidates()).isNotEmpty().hasSizeLessThanOrEqualTo(3);
        assertThat(aliceStyle.candidates().getFirst().snippetId()).isNotBlank();
        assertThat(aliceStyle.candidates().getFirst().messages()).isNotEmpty();

        // ADR 0008 §2 / Cadence Protocol v1.4 §4.2: get_pacing_history omits denylisted 404 without oracle,
        // returns non-plaintext chronological metadata, and truncates newest-first while sorting ascending.
        PacingHistoryResponse pacingFull = readOnlyClient.getPacingHistory(
                new PacingHistoryQuery(List.of(101L, 404L), null, null, null, null, null));
        assertThat(pacingFull.truncated()).isFalse();
        assertThat(pacingFull.chats()).singleElement().satisfies(chat -> {
            assertThat(chat.chatId()).isEqualTo(101L);
            assertThat(chat.displayName()).isEqualTo("Alice");
            assertThat(chat.totalMessagesInWindow()).isEqualTo(10);
            assertThat(chat.truncated()).isFalse();
            assertThat(chat.messages())
                    .extracting(PacingHistoryResponse.PacingMessage::msgId)
                    .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 10L, 11L, 12L);
            assertThat(chat.messages().getFirst().origin()).isEqualTo("peer");
            assertThat(chat.messages().getFirst().isOutgoing()).isFalse();
            assertThat(chat.messages().getFirst().charLen()).isEqualTo("morning! did you sleep well?".length());
            assertThat(chat.messages().getFirst().endsWithQuestion()).isTrue();
            assertThat(chat.messages().get(1).origin()).isEqualTo("human");
            assertThat(chat.messages().get(1).isOutgoing()).isTrue();
            assertThat(chat.messages().get(1).endsWithQuestion()).isFalse();
        });

        PacingHistoryResponse pacingTruncated = readOnlyClient.getPacingHistory(
                PacingHistoryQuery.forChat(101L, null, null, 3));
        assertThat(pacingTruncated.truncated()).isTrue();
        assertThat(pacingTruncated.chats()).singleElement().satisfies(chat -> {
            assertThat(chat.chatId()).isEqualTo(101L);
            assertThat(chat.totalMessagesInWindow()).isEqualTo(10);
            assertThat(chat.truncated()).isTrue();
            assertThat(chat.messages())
                    .extracting(PacingHistoryResponse.PacingMessage::msgId)
                    .containsExactly(10L, 11L, 12L);
        });

        // Static DENYLISTED_CHAT_IDS fuse rejects 404 on /mcp/ro and /mcp control surface.
        assertThatThrownBy(() -> readOnlyClient.readChat(404L, 10, null, null, null))
                .isInstanceOf(TgCadenceToolException.class)
                .satisfies(ex -> assertThat(((TgCadenceToolException) ex).reason())
                        .isEqualTo(WritePolicyReason.DENYLISTED_CHAT));
        assertThatThrownBy(() -> controlClient.mintDialogToken(404L, "rw", 900))
                .isInstanceOf(TgCadenceToolException.class)
                .satisfies(ex -> assertThat(((TgCadenceToolException) ex).reason())
                        .isEqualTo(WritePolicyReason.DENYLISTED_CHAT));

        // 2. TgCadenceControlClient (/mcp): scoped mint_dialog_token ("ro" vs "rw")
        MintedDialogTokenResponse mintedRo = controlClient.mintDialogToken(101L, "ro", 900);
        assertThat(mintedRo.chatId()).isEqualTo(101L);
        assertThat(mintedRo.mode()).isEqualTo("ro");
        try (DialogMcpClient roDialog = dialogMcpClientFactory.open(
                mintedRo.dialogMcpUrl(), mintedRo.dialogMcpToken())) {
            assertThat(roDialog.readChat(null, null, null, null).chatId()).isEqualTo(101L);
            assertThatThrownBy(() -> roDialog.sendMessage(
                            List.of(OutboundBubble.plain("ro cannot send")), false, null, null, null, null, null, null))
                    .isInstanceOf(TgCadenceToolException.class);
        }

        MintedDialogTokenResponse minted = controlClient.mintDialogToken(101L, "rw", 900);
        assertThat(minted.chatId()).isEqualTo(101L);
        assertThat(minted.mode()).isEqualTo("rw");
        assertThat(minted.dialogMcpUrl()).isEqualTo(harness.baseUrl() + "/mcp/dialog");
        assertThat(minted.dialogMcpToken()).contains(".");

        // 3. DialogMcpClient (/mcp/dialog): read, search, send_message/send_reaction/mark_as_read, cancel_outbound_jobs, READ_ONLY_MODE
        String envoyWebhookUrl = "http://127.0.0.1:" + envoyPort + "/webhooks/tg-cadence";
        harness.setWebhookUrl(envoyWebhookUrl);
        try (DialogMcpClient dialog = dialogMcpClientFactory.open(
                minted.dialogMcpUrl(), minted.dialogMcpToken())) {
            ReadChatResponse dlgAlice = dialog.readChat(null, null, null, null);
            assertThat(dlgAlice.chatId()).isEqualTo(101L);
            assertThat(dlgAlice.displayName()).isEqualTo("Alice");
            assertThat(dlgAlice.onlineStatus()).isEqualTo("online");
            assertThat(dlgAlice.daemonInChat()).isFalse();
            assertThat(dlgAlice.daemonTyping()).isFalse();
            assertThat(dlgAlice.motorPhase()).isEqualTo("idle");
            assertThat(dlgAlice.viewportHoldRemainingSec()).isNull();
            assertThat(dlgAlice.lastHumanMessageAt()).isEqualTo(roAlice.lastHumanMessageAt());
            assertThat(dlgAlice.messages()).extracting(MessageRecord::msgId).contains(10L, 11L, 12L);

            SearchChatHistoryResponse search = dialog.searchChatHistory("coffee", 5);
            assertThat(search.chatId()).isEqualTo(101L);
            assertThat(search.matches()).hasSize(1);
            assertThat(search.matches().getFirst().msgId()).isEqualTo(10L);

            OutboundJobQueuedResponse sendQueued = dialog.sendMessage(
                    List.of(new OutboundBubble("on my way!", 12L), new OutboundBubble("5 mins", 10L)),
                    true,
                    0.5,
                    45.0,
                    0.05,
                    null,
                    null,
                    null);
            assertThat(sendQueued.status()).isEqualTo("queued");
            assertThat(sendQueued.jobId()).isNotBlank();
            assertThat(sendQueued.queuePosition()).isGreaterThanOrEqualTo(1);

            OutboundJobRecord sentJob = pollJobUntil(
                    dialog, sendQueued.jobId(), job -> "sent".equals(job.status()));
            assertThat(sentJob.chatId()).isEqualTo(101L);
            assertThat(sentJob.jobType()).isEqualTo("send_message");
            assertThat(sentJob.bubbles()).containsExactly(
                    new OutboundBubble("on my way!", 12L),
                    new OutboundBubble("5 mins", 10L));
            assertThat(sentJob.sentMsgIds()).hasSize(2);
            ReadChatResponse whileInHold = dialog.readChat(null, null, null, null);
            assertThat(whileInHold.daemonInChat()).isTrue();
            assertThat(whileInHold.daemonTyping()).isFalse();
            assertThat(whileInHold.motorPhase()).isEqualTo("viewport_hold");
            assertThat(whileInHold.viewportHoldRemainingSec()).isNotNull().isPositive();

            // ADR 0010 §3: Signed daemon_activity webhook populates ConnectorActivityCache with v1.5 telemetry.
            awaitCondition(
                    () -> connectorActivityCache.findByChatId(101L)
                            .map(c -> c.daemonInChat() && "viewport_hold".equals(c.motorPhase()))
                            .orElse(false),
                    "Timed out waiting for daemon_activity viewport_hold webhook in ConnectorActivityCache");

            PacingHistoryResponse afterDaemonSend = readOnlyClient.getPacingHistory(
                    new PacingHistoryQuery(List.of(101L), null, null, null, null, null));
            assertThat(afterDaemonSend.chats()).singleElement().satisfies(chat ->
                    assertThat(chat.messages().stream()
                            .filter(msg -> sentJob.sentMsgIds().contains(msg.msgId()))
                            .toList())
                            .hasSize(2)
                            .allSatisfy(msg -> {
                                assertThat(msg.isOutgoing()).isTrue();
                                assertThat(msg.origin()).isEqualTo("daemon");
                            }));

            LeaveChatResponse leftAfterSend = dialog.leaveChat(0.0, 0.05);
            assertThat(leftAfterSend.status()).isEqualTo("closed");
            assertThat(leftAfterSend.chatId()).isEqualTo(101L);
            assertThat(leftAfterSend.inChat()).isFalse();
            assertThat(dialog.readChat(null, null, null, null).daemonInChat()).isFalse();

            OutboundJobQueuedResponse reactQueued =
                    dialog.sendReaction(12L, "👍", true, 0.5, 45.0, 0.05, null, null);
            assertThat(reactQueued.status()).isEqualTo("queued");
            OutboundJobRecord reactJob = pollJobUntil(
                    dialog, reactQueued.jobId(), job -> "completed".equals(job.status()));
            assertThat(reactJob.jobType()).isEqualTo("send_reaction");
            assertThat(dialog.readChat(null, null, null, null).daemonInChat()).isTrue();
            assertThat(dialog.leaveChat(0.0, 0.05).inChat()).isFalse();

            OutboundJobQueuedResponse readQueued = dialog.markAsRead(12L, 45.0, 0.05, null, null, null);
            assertThat(readQueued.status()).isEqualTo("queued");
            OutboundJobRecord readJob = pollJobUntil(
                    dialog, readQueued.jobId(), job -> "completed".equals(job.status()));
            assertThat(readJob.jobType()).isEqualTo("mark_as_read");
            ReadChatResponse afterMarkRead = dialog.readChat(null, null, null, null);
            assertThat(afterMarkRead.daemonInChat()).isTrue();
            assertThat(afterMarkRead.unreadCount()).isZero();
            assertThat(dialog.leaveChat(0.0, 0.05).inChat()).isFalse();
            assertThat(dialog.readChat(null, null, null, null).daemonInChat()).isFalse();

            // ADR 0006 §1: cancel_outbound_jobs replaces pause_autonomy on both /mcp/dialog and /mcp.
            CancelOutboundJobsResponse cancelled = dialog.cancelOutboundJobs("manual loopback check");
            assertThat(cancelled.status()).isEqualTo("cancelled");
            assertThat(cancelled.chatId()).isEqualTo(101L);

            CancelOutboundJobsResponse controlCancelled =
                    controlClient.cancelOutboundJobs(101L, "control loopback check");
            assertThat(controlCancelled.status()).isEqualTo("cancelled");
            assertThat(controlCancelled.chatId()).isEqualTo(101L);

            // Cadence Protocol v1.5 §4.1: control-surface send_human_message sends synchronously with
            // origin="human", updates last_human_message_at, suppresses takeover cooldown when requested,
            // and emits daemon_activity with latest_msg_id.
            SendHumanMessageResponse humanSent = controlClient.sendHumanMessage(
                    101L, "Quick manual note from Dashboard", 12L, true, true);
            assertThat(humanSent.status()).isEqualTo("sent");
            assertThat(humanSent.chatId()).isEqualTo(101L);
            assertThat(humanSent.msgId()).isPositive();
            assertThat(humanSent.origin()).isEqualTo("human");
            ReadChatResponse afterManualSend = readOnlyClient.readChat(101L, 10, null, null, null);
            assertThat(afterManualSend.humanActiveInChatRecently()).isFalse();
            assertThat(afterManualSend.lastHumanMessageAt()).isNotNull();
            assertThat(afterManualSend.messages())
                    .anySatisfy(m -> {
                        assertThat(m.msgId()).isEqualTo(humanSent.msgId());
                        assertThat(m.origin()).isEqualTo("human");
                        assertThat(m.text()).isEqualTo("Quick manual note from Dashboard");
                        assertThat(m.replyToMsgId()).isEqualTo(12L);
                    });
            awaitCondition(
                    () -> connectorActivityCache.findByChatId(101L)
                            .map(c -> c.latestMsgId() != null && c.latestMsgId() >= humanSent.msgId())
                            .orElse(false),
                    "Expected daemon_activity webhook carrying send_human_message latest_msg_id");

            // Static READ_ONLY_MODE fuse rejects write tools with [read_only_mode].
            harness.setReadOnlyMode(true);
            try {
                assertThatThrownBy(() -> dialog.sendMessage(
                                List.of(OutboundBubble.plain("blocked while read-only")),
                                true,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null))
                        .isInstanceOf(TgCadenceToolException.class)
                        .satisfies(ex -> {
                            TgCadenceToolException toolEx = (TgCadenceToolException) ex;
                            assertThat(toolEx.reason()).isEqualTo(WritePolicyReason.READ_ONLY_MODE);
                            assertThat(toolEx.isSilentAbort()).isFalse();
                        });
            } finally {
                harness.setReadOnlyMode(false);
            }

            // 4. Trigger real human takeover in tg-cadence and verify [human_takeover_active] silent-abort framing + last_human_message_at update.
            Long humanTsBefore = roAlice.lastHumanMessageAt();
            harness.triggerTakeover(101L, "owner took over manually");

            assertThatThrownBy(() -> dialog.sendMessage(
                            List.of(OutboundBubble.plain("should abort silently")),
                            true,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null))
                    .isInstanceOf(TgCadenceToolException.class)
                    .satisfies(ex -> {
                        TgCadenceToolException toolEx = (TgCadenceToolException) ex;
                        assertThat(toolEx.reason()).isEqualTo(WritePolicyReason.HUMAN_TAKEOVER_ACTIVE);
                        assertThat(toolEx.isSilentAbort()).isTrue();
                        assertThat(toolEx.detail()).isNotBlank();
                    });
            Long humanTsAfter = readOnlyClient.readChat(101L, 5, null, null, null).lastHumanMessageAt();
            assertThat(humanTsAfter).isNotNull().isGreaterThanOrEqualTo(humanTsBefore);
        }

        // 5a. Real WebhookDispatcher tokenless peer_message + peer_typing + edit collapse -> Envoy settler -> Envoy-minted DialogMcpClient
        receivedTurns.clear();
        long bobMsgId = harness.triggerPeerMessage(202L, "are you around?", envoyWebhookUrl);
        harness.triggerPeerTyping(202L, true, envoyWebhookUrl);
        Thread.sleep(380);
        assertThat(receivedTurns.peek())
                .withFailMessage("peer_typing should have extended settle timer beyond base-max (300ms)")
                .isNull();
        harness.triggerPeerMessageEdit(202L, bobMsgId, "are you around now?", envoyWebhookUrl);

        DialogTurnContext turn = receivedTurns.poll(10, TimeUnit.SECONDS);
        assertThat(turn)
                .withFailMessage("No webhook turn received; harness stderr=%s", harness.stderrText())
                .isNotNull();
        assertThat(turn.chatId()).isEqualTo(202L);
        IncomingBurstWebhookPayload payload = turn.latestBurst();
        assertThat(payload.event()).isEqualTo("peer_message");
        assertThat(payload.displayName()).isEqualTo("Bob");
        assertThat(payload.burstMessages()).hasSize(1);
        WebhookBurstMessage settledMsg = payload.burstMessages().getFirst();
        assertThat(settledMsg.msgId()).isEqualTo(bobMsgId);
        assertThat(settledMsg.text()).isEqualTo("are you around now?");
        assertThat(settledMsg.edited()).isFalse();
        assertThat(settledMsg.previousText()).isNull();
        assertThat(payload.daemonInChat()).isFalse();
        assertThat(payload.lastDaemonInChatAt()).isNull();

        MintedDialogTokenResponse bobMinted = controlClient.mintDialogToken(202L, "rw", 900);
        try (DialogMcpClient bobDialog = dialogMcpClientFactory.open(
                bobMinted.dialogMcpUrl(), bobMinted.dialogMcpToken())) {
            ReadChatResponse bobChat = bobDialog.readChat(null, null, null, null);
            assertThat(bobChat.chatId()).isEqualTo(202L);
            assertThat(bobChat.displayName()).isEqualTo("Bob");
            assertThat(bobChat.messages())
                    .extracting(MessageRecord::text)
                    .contains("please send the invoice", "are you around now?");
        }

        // 5b. Real WebhookDispatcher peer_message followed immediately by human_takeover cancels unsettled burst
        receivedTurns.clear();
        harness.triggerPeerMessage(303L, "hey, quick question", envoyWebhookUrl);
        harness.triggerTakeover(303L, "owner took over", envoyWebhookUrl);
        assertThat(receivedTurns.poll(500, TimeUnit.MILLISECONDS)).isNull();

        // 5c. ADR 0006 §1, §4 & ADR 0010 §3: Envoy-owned observe_only (505) and paused (606) chats
        // short-circuit peer_message at ingress while still recording pre-ingress peer_typing observability.
        receivedTurns.clear();
        harness.triggerPeerTyping(606L, true, envoyWebhookUrl);
        assertThat(incomingBurstSettler.activePeerTypingExpiresAt(606L)).isNotNull();
        harness.triggerPeerMessage(505L, "should drop observe_only", envoyWebhookUrl);
        harness.triggerPeerMessage(606L, "should drop paused", envoyWebhookUrl);
        assertThat(incomingBurstSettler.activePeerTypingExpiresAt(606L)).isNull();
        assertThat(receivedTurns.poll(450, TimeUnit.MILLISECONDS)).isNull();
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, String failureMessage)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(5));
        while (Instant.now().isBefore(deadline)) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError(failureMessage);
    }

    private static OutboundJobRecord pollJobUntil(
            DialogMcpClient client, String jobId, Predicate<OutboundJobRecord> condition)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        OutboundJobRecord latest = null;
        while (Instant.now().isBefore(deadline)) {
            latest = client.getJobStatus(jobId);
            if (condition.test(latest)) {
                return latest;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for job " + jobId + "; last state=" + latest);
    }

    private static Optional<Path> findSiblingTgCadenceRepo() {
        String envOverride = System.getenv("TG_CADENCE_REPO_DIR");
        if (envOverride != null && !envOverride.isBlank()) {
            Path candidate = Path.of(envOverride.strip()).toAbsolutePath().normalize();
            return isUsableTgCadenceRepo(candidate) ? Optional.of(candidate) : Optional.empty();
        }

        Path cursor = Path.of("").toAbsolutePath().normalize();
        for (int depth = 0; depth < 5 && cursor != null; depth++) {
            Path candidate = cursor.resolve("tg-cadence").normalize();
            if (isUsableTgCadenceRepo(candidate)) {
                return Optional.of(candidate);
            }
            cursor = cursor.getParent();
        }
        return Optional.empty();
    }

    private static boolean isUsableTgCadenceRepo(Path repoDir) {
        return Files.isRegularFile(repoDir.resolve("src/tg_cadence/__init__.py"))
                && Files.isExecutable(repoDir.resolve(".venv/bin/python"));
    }

    private static final class PythonLoopbackHarness implements AutoCloseable {

        private final Process process;
        private final String baseUrl;
        private final String controlToken;
        private final String roToken;
        private final HttpClient httpClient;
        private final List<String> stderrTail;

        private PythonLoopbackHarness(
                Process process,
                String baseUrl,
                String controlToken,
                String roToken,
                List<String> stderrTail) {
            this.process = process;
            this.baseUrl = baseUrl;
            this.controlToken = controlToken;
            this.roToken = roToken;
            this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            this.stderrTail = stderrTail;
        }

        static PythonLoopbackHarness start(Path tgCadenceDir, Path harnessScript, Path dbPath)
                throws Exception {
            Path pythonBin = tgCadenceDir.resolve(".venv/bin/python");
            ProcessBuilder pb = new ProcessBuilder(
                    pythonBin.toString(),
                    harnessScript.toString(),
                    "--db-path",
                    dbPath.toString(),
                    "--mcp-secret",
                    MCP_SECRET,
                    "--webhook-secret",
                    WEBHOOK_SECRET);
            pb.environment().put("PYTHONPATH", tgCadenceDir.resolve("src").toString());
            pb.environment().put("PYTHONUNBUFFERED", "1");
            for (String proxyVar : List.of(
                    "HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy")) {
                pb.environment().remove(proxyVar);
            }

            Process process = pb.start();
            List<String> stderrLines = java.util.Collections.synchronizedList(new ArrayList<>());
            Thread stderrDrain = Thread.ofVirtual().start(() -> {
                try (BufferedReader err = new BufferedReader(
                        new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = err.readLine()) != null) {
                        if (stderrLines.size() < 200) {
                            stderrLines.add(line);
                        }
                    }
                } catch (IOException ignored) {
                    // Process closed.
                }
            });

            BufferedReader out = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            String readyLine = out.readLine();
            if (readyLine == null) {
                stderrDrain.join(1000);
                process.destroyForcibly();
                throw new IllegalStateException(
                        "tg-cadence loopback harness exited before emitting ready line; stderr="
                                + String.join("\n", stderrLines));
            }
            JsonNode readyJson = JSON_MAPPER.readTree(readyLine);
            if (!readyJson.path("ready").asBoolean(false)) {
                process.destroyForcibly();
                throw new IllegalStateException("Unexpected ready payload from harness: " + readyLine);
            }

            // Keep draining stdout asynchronously so child never blocks on pipe buffer.
            Thread.ofVirtual().start(() -> {
                try (out) {
                    while (out.readLine() != null) {
                        // Discard subsequent stdout.
                    }
                } catch (IOException ignored) {
                    // Process closed.
                }
            });

            return new PythonLoopbackHarness(
                    process,
                    readyJson.path("base_url").asString(),
                    readyJson.path("control_token").asString(),
                    readyJson.path("ro_token").asString(),
                    stderrLines);
        }

        String baseUrl() {
            return baseUrl;
        }

        String controlToken() {
            return controlToken;
        }

        String roToken() {
            return roToken;
        }

        String stderrText() {
            synchronized (stderrTail) {
                return String.join("\n", stderrTail);
            }
        }

        void triggerTakeover(long chatId, String text) throws Exception {
            postHarnessJson("/_harness/trigger_takeover", Map.of("chat_id", chatId, "text", text));
        }

        void triggerTakeover(long chatId, String text, String webhookUrl) throws Exception {
            postHarnessJson(
                    "/_harness/trigger_takeover",
                    Map.of("chat_id", chatId, "text", text, "webhook_url", webhookUrl));
        }

        long triggerPeerMessage(long chatId, String text, String webhookUrl) throws Exception {
            JsonNode resp = postHarnessJson(
                    "/_harness/trigger_peer_message",
                    Map.of("chat_id", chatId, "text", text, "webhook_url", webhookUrl));
            return resp.path("msg_id").asLong();
        }

        void triggerPeerMessageEdit(long chatId, long msgId, String text, String webhookUrl)
                throws Exception {
            postHarnessJson(
                    "/_harness/trigger_peer_message",
                    Map.of(
                            "chat_id", chatId,
                            "msg_id", msgId,
                            "text", text,
                            "edited", true,
                            "webhook_url", webhookUrl));
        }

        void triggerPeerTyping(long chatId, boolean typing, String webhookUrl) throws Exception {
            postHarnessJson(
                    "/_harness/trigger_peer_typing",
                    Map.of("chat_id", chatId, "typing", typing, "webhook_url", webhookUrl));
        }

        void setReadOnlyMode(boolean enabled) throws Exception {
            postHarnessJson("/_harness/set_read_only_mode", Map.of("enabled", enabled));
        }

        void setWebhookUrl(String webhookUrl) throws Exception {
            postHarnessJson("/_harness/set_webhook_url", Map.of("webhook_url", webhookUrl));
        }

        private JsonNode postHarnessJson(String path, Map<String, Object> body) throws Exception {
            String json = JSON_MAPPER.writeValueAsString(body);
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode())
                    .withFailMessage(
                            "Harness %s returned %s: %s (stderr=%s)",
                            path, resp.statusCode(), resp.body(), String.join("\n", stderrTail))
                    .isEqualTo(200);
            return JSON_MAPPER.readTree(resp.body());
        }

        @Override
        public void close() {
            httpClient.close();
            if (process.isAlive()) {
                process.destroy();
                try {
                    if (!process.waitFor(5, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                        process.waitFor(3, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                }
            }
        }
    }
}
