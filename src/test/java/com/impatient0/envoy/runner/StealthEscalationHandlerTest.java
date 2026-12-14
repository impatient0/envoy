package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.LeaveChatResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.HermesWebhookEvent;
import com.impatient0.envoy.webhook.HermesWebhookProperties;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class StealthEscalationHandlerTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-11-28T12:00:00Z");

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private MutableClock clock;
    private RunnerProperties runnerProperties;
    private HermesWebhookClient hermesClient;
    private ResolvedPolicy autonomousPolicy;
    private ResolvedPolicy shadowPolicy;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withStatus(202).withBody("{\"status\":\"accepted\"}")));

        clock = new MutableClock(NOW);
        runnerProperties = new RunnerProperties();
        runnerProperties.setSoftStallPollInterval(Duration.ofSeconds(1));
        runnerProperties.setSoftStallDrainTimeout(Duration.ofSeconds(5));

        HermesWebhookProperties hermesProps = new HermesWebhookProperties(
                wireMock.baseUrl() + "/webhooks/envoy",
                "hermes-secret",
                Duration.ofSeconds(3),
                Duration.ofSeconds(10),
                1,
                Duration.ZERO);
        hermesClient = StateWebhookFixtures.hermesWebhookClient(
                hermesProps, HttpClient.newHttpClient(), JSON_MAPPER, clock);

        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyResolver policyResolver = PolicyResolver.forStaticCatalog(catalog);
        autonomousPolicy = policyResolver.resolve(100L, List.of("client"));
        shadowPolicy = policyResolver.resolve(200L, List.of("friend", "shadow"));
    }

    @Test
    void downgradesToMode1SilentEscalationWhenUnreadNonZeroOrReasonNotAllowlisted() throws Exception {
        RecordingDialogClient dialog = new RecordingDialogClient();
        StealthEscalationHandler handler = RunnerFixtures.stealthEscalationHandler(
                hermesClient, runnerProperties, clock, ms -> clock.advance(Duration.ofMillis(ms)));

        // Unread > 0 even with allowlisted reason and softStallBubbles -> Mode 1 silent.
        EscalationRequest unreadReq = RunnerFixtures.escalationRequest(
                101L,
                "Alice",
                autonomousPolicy,
                2,
                "large_video",
                "Peer sent huge video",
                "Wait a sec",
                List.of("sec, checking on pc"),
                0.75,
                new HermesWebhookEvent.MediaThumbnail("image/jpeg", "dGh1bWI="));
        handler.handle(unreadReq, dialog);

        // Unallowlisted reason (financial_commitment) even with unread == 0 -> Mode 1 silent.
        EscalationRequest financialReq = RunnerFixtures.escalationRequest(
                102L,
                "Bob",
                autonomousPolicy,
                0,
                "financial_commitment",
                "Wants $5000 invoice approval",
                null,
                List.of("let me check"),
                0.5,
                null);
        handler.handle(financialReq, dialog);

        assertThat(dialog.calls).containsExactly("cancel:large_video", "cancel:financial_commitment");
        var requests = wireMock.findAll(postRequestedFor(urlEqualTo("/webhooks/envoy")));
        assertThat(requests).hasSize(2);

        JsonNode first = JSON_MAPPER.readTree(requests.get(0).getBodyAsString());
        assertThat(first.get("mode").asString()).isEqualTo("silent");
        assertThat(first.get("autonomy_paused").asBoolean()).isTrue();
        assertThat(first.get("unread_count").asInt()).isEqualTo(2);
        assertThat(first.get("soft_stall_status")).isNull();
        assertThat(first.get("media_thumbnail").get("mime_type").asString()).isEqualTo("image/jpeg");
        assertThat(first.get("media_thumbnail").get("base64").asString()).isEqualTo("dGh1bWI=");

        JsonNode second = JSON_MAPPER.readTree(requests.get(1).getBodyAsString());
        assertThat(second.get("mode").asString()).isEqualTo("silent");
        assertThat(second.get("reason").asString()).isEqualTo("financial_commitment");
        assertThat(second.get("autonomy_paused").asBoolean()).isTrue();
    }

    @Test
    void mode1SkipsCancelWhenShadowModeAndHandlesHumanTakeoverCleanly() throws Exception {
        RecordingDialogClient dialog = new RecordingDialogClient();
        StealthEscalationHandler handler = RunnerFixtures.stealthEscalationHandler(
                hermesClient, runnerProperties, clock, ms -> {});

        // Shadow/read-only skips cancel_outbound_jobs but still alerts Hermes.
        EscalationRequest shadowReq = RunnerFixtures.escalationRequest(
                201L, "Carl", shadowPolicy, 0, "large_video", "Shadow video", null, List.of("sec"), 1.0, null);
        handler.handle(shadowReq, dialog);
        assertThat(dialog.calls).isEmpty();

        // Mode 1 cancel_outbound_jobs throwing [human_takeover_active] does not throw and still alerts Hermes,
        // while Envoy still persists autonomy_paused = true in chat_settings (ADR 0006 §4).
        dialog.throwTakeoverOnCancel = true;
        EscalationRequest takeoverReq = RunnerFixtures.escalationRequest(
                202L, "Dana", autonomousPolicy, 1, "prompt_injection", "Suspected injection", null, List.of(), 1.0, null);
        handler.handle(takeoverReq, dialog);

        var requests = wireMock.findAll(postRequestedFor(urlEqualTo("/webhooks/envoy")));
        assertThat(requests).hasSize(2);
        assertThat(JSON_MAPPER.readTree(requests.get(0).getBodyAsString()).get("autonomy_paused").asBoolean()).isFalse();
        assertThat(JSON_MAPPER.readTree(requests.get(1).getBodyAsString()).get("autonomy_paused").asBoolean()).isTrue();
    }

    @Test
    void mode2SoftStallDrainsJobToSentBeforeCancellingOutboundJobsAndEmittingAlert() throws Exception {
        RecordingDialogClient dialog = new RecordingDialogClient();
        dialog.jobStatuses.addAll(List.of("queued", "in_progress", "sent"));

        StealthEscalationHandler handler = RunnerFixtures.stealthEscalationHandler(
                hermesClient, runnerProperties, clock, ms -> clock.advance(Duration.ofMillis(ms)));

        EscalationRequest req = RunnerFixtures.escalationRequest(
                301L,
                "Eve",
                autonomousPolicy,
                0,
                "large_video",
                "Peer sent 90MB video",
                "Watch on desktop",
                List.of("секунду", "с компа посмотрю"),
                0.42,
                null);
        handler.handle(req, dialog);

        // Strict ordering: send_message -> get_job_status polls -> cancel_outbound_jobs (never before drain!).
        assertThat(dialog.calls).containsExactly(
                "send:[секунду, с компа посмотрю]:markRead=false:patience=0.42",
                "status:job-stall-1->queued",
                "status:job-stall-1->in_progress",
                "status:job-stall-1->sent",
                "cancel:large_video");

        var requests = wireMock.findAll(postRequestedFor(urlEqualTo("/webhooks/envoy")));
        assertThat(requests).hasSize(1);
        JsonNode json = JSON_MAPPER.readTree(requests.getFirst().getBodyAsString());
        assertThat(json.get("mode").asString()).isEqualTo("soft_stall");
        assertThat(json.get("soft_stall_status").asString()).isEqualTo("sent");
        assertThat(json.get("autonomy_paused").asBoolean()).isTrue();
    }

    @Test
    void mode2AbortsSilentlyWithoutCancellingOrAlertingOnHumanTakeover() throws Exception {
        RecordingDialogClient dialog = new RecordingDialogClient();
        dialog.throwTakeoverOnSend = true;

        StealthEscalationHandler handler = RunnerFixtures.stealthEscalationHandler(
                hermesClient, runnerProperties, clock, ms -> {});
        EscalationRequest req = RunnerFixtures.escalationRequest(
                401L, "Frank", autonomousPolicy, 0, "capability_limit", "Need lookup", null, List.of("sec"), 1.0, null);
        handler.handle(req, dialog);
        assertThat(dialog.calls).containsExactly("send_takeover");
        assertThat(wireMock.getAllServeEvents()).isEmpty();

        // Also when get_job_status transitions to aborted_human_takeover during polling.
        RecordingDialogClient dialog2 = new RecordingDialogClient();
        dialog2.jobStatuses.addAll(List.of("in_progress", "aborted_human_takeover"));
        handler.handle(req, dialog2);
        assertThat(dialog2.calls).containsExactly(
                "send:[sec]:markRead=false:patience=1.0",
                "status:job-stall-1->in_progress",
                "status:job-stall-1->aborted_human_takeover");
        assertThat(wireMock.getAllServeEvents()).isEmpty();
    }

    @Test
    void mode2AllowsSoftStallWithMarkReadWhenRecentlyInChatOnUnreadMedia() throws Exception {
        RecordingDialogClient dialog = new RecordingDialogClient();
        dialog.jobStatuses.add("sent");

        StealthEscalationHandler handler = RunnerFixtures.stealthEscalationHandler(
                hermesClient, runnerProperties, clock, ms -> {});

        EscalationRequest recentUnreadReq = new EscalationRequest(
                701L,
                "Ivan",
                autonomousPolicy,
                2,
                "vision_unsupported",
                "Peer sent photo to text-only model",
                null,
                List.of("сек, гляну с телефона"),
                0.6,
                new HermesWebhookEvent.MediaThumbnail("image/jpeg", "dGh1bWI="),
                true);
        handler.handle(recentUnreadReq, dialog);

        assertThat(dialog.calls).containsExactly(
                "send:[сек, гляну с телефона]:markRead=true:patience=0.6",
                "status:job-stall-1->sent",
                "cancel:vision_unsupported");

        var requests = wireMock.findAll(postRequestedFor(urlEqualTo("/webhooks/envoy")));
        assertThat(requests).hasSize(1);
        JsonNode json = JSON_MAPPER.readTree(requests.getFirst().getBodyAsString());
        assertThat(json.get("mode").asString()).isEqualTo("soft_stall");
        assertThat(json.get("reason").asString()).isEqualTo("vision_unsupported");
        assertThat(json.get("unread_count").asInt()).isEqualTo(2);
        assertThat(json.get("soft_stall_status").asString()).isEqualTo("sent");
        assertThat(json.get("autonomy_paused").asBoolean()).isTrue();
    }

    @Test
    void mode2StillCancelsAndAlertsOnAbortedNewMessageCancelledFailedOrTimeout() throws Exception {
        for (String terminalStatus : List.of("aborted_new_message", "cancelled", "failed")) {
            wireMock.resetAll();
            wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                    .willReturn(aResponse().withStatus(202)));

            RecordingDialogClient dialog = new RecordingDialogClient();
            dialog.jobStatuses.add(terminalStatus);
            StealthEscalationHandler handler = RunnerFixtures.stealthEscalationHandler(
                    hermesClient, runnerProperties, clock, ms -> {});
            EscalationRequest req = RunnerFixtures.escalationRequest(
                    501L, "Grace", autonomousPolicy, 0, "unsupported_media", "Archive", null, List.of("sec"), 1.0, null);

            handler.handle(req, dialog);

            assertThat(dialog.calls).containsExactly(
                    "send:[sec]:markRead=false:patience=1.0",
                    "status:job-stall-1->" + terminalStatus,
                    "cancel:unsupported_media");
            JsonNode json = JSON_MAPPER.readTree(
                    wireMock.findAll(postRequestedFor(urlEqualTo("/webhooks/envoy"))).getFirst().getBodyAsString());
            assertThat(json.get("mode").asString()).isEqualTo("soft_stall");
            assertThat(json.get("soft_stall_status").asString()).isEqualTo(terminalStatus);
            assertThat(json.get("autonomy_paused").asBoolean()).isTrue();
        }

        // Drain timeout case.
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy")).willReturn(aResponse().withStatus(202)));
        RecordingDialogClient timeoutDialog = new RecordingDialogClient();
        timeoutDialog.defaultStatus = "in_progress";
        StealthEscalationHandler handler = RunnerFixtures.stealthEscalationHandler(
                hermesClient, runnerProperties, clock, ms -> clock.advance(Duration.ofMillis(ms)));
        EscalationRequest req = RunnerFixtures.escalationRequest(
                502L, "Grace", autonomousPolicy, 0, "owner_lookup_required", "Calendar", null, List.of("sec"), 1.0, null);

        handler.handle(req, timeoutDialog);

        assertThat(timeoutDialog.calls).last().isEqualTo("cancel:owner_lookup_required");
        JsonNode json = JSON_MAPPER.readTree(
                wireMock.findAll(postRequestedFor(urlEqualTo("/webhooks/envoy"))).getFirst().getBodyAsString());
        assertThat(json.get("mode").asString()).isEqualTo("soft_stall");
        assertThat(json.get("soft_stall_status").asString()).isEqualTo("timeout");
        assertThat(json.get("autonomy_paused").asBoolean()).isTrue();
    }

    @Test
    void midDrainInterruptionChecksStatusOnceThenCancelsAndAlertsUnlessHumanTakeover() throws Exception {
        RecordingDialogClient dialog = new RecordingDialogClient();
        dialog.jobStatuses.addAll(List.of("in_progress", "in_progress"));
        AtomicBoolean hermesSawClearedInterruptFlag = new AtomicBoolean(false);
        StealthEscalationHandler.Sleeper interruptingSleeper = ms -> {
            throw new InterruptedException("new peer burst arrived");
        };

        // WireMock doesn't inspect thread interrupt flag, so verify directly and via HTTP delivery success.
        StealthEscalationHandler handler = RunnerFixtures.stealthEscalationHandler(
                hermesClient, runnerProperties, clock, interruptingSleeper);
        EscalationRequest req = RunnerFixtures.escalationRequest(
                601L, "Heidi", autonomousPolicy, 0, "tool_unavailable", "No tool", null, List.of("минуту"), 1.0, null);

        try {
            handler.handle(req, dialog);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            hermesSawClearedInterruptFlag.set(true);
        } finally {
            Thread.interrupted(); // clear interrupt flag for JUnit thread hygiene
        }

        assertThat(hermesSawClearedInterruptFlag).isTrue();
        assertThat(dialog.calls).containsExactly(
                "send:[минуту]:markRead=false:patience=1.0",
                "status:job-stall-1->in_progress",
                "status:job-stall-1->in_progress",
                "cancel:tool_unavailable");
        var requests = wireMock.findAll(postRequestedFor(urlEqualTo("/webhooks/envoy")));
        assertThat(requests).hasSize(1);
        JsonNode json = JSON_MAPPER.readTree(requests.getFirst().getBodyAsString());
        assertThat(json.get("mode").asString()).isEqualTo("soft_stall");
        assertThat(json.get("soft_stall_status").asString()).isEqualTo("in_progress");
        assertThat(json.get("autonomy_paused").asBoolean()).isTrue();

        // If post-interrupt status check sees aborted_human_takeover, skip cancel and Hermes alert.
        wireMock.resetAll();
        RecordingDialogClient takeoverOnInterrupt = new RecordingDialogClient();
        takeoverOnInterrupt.jobStatuses.addAll(List.of("in_progress", "aborted_human_takeover"));
        try {
            handler.handle(req, takeoverOnInterrupt);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(takeoverOnInterrupt.calls).containsExactly(
                "send:[минуту]:markRead=false:patience=1.0",
                "status:job-stall-1->in_progress",
                "status:job-stall-1->aborted_human_takeover");
        assertThat(wireMock.getAllServeEvents()).isEmpty();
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
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static final class RecordingDialogClient implements DialogClient {
        final List<String> calls = new ArrayList<>();
        final Queue<String> jobStatuses = new ArrayDeque<>();
        String defaultStatus = "sent";
        boolean throwTakeoverOnSend;
        boolean throwTakeoverOnCancel;

        @Override
        public ReadChatResponse readChat() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SearchChatHistoryResponse searchChatHistory(String query, Integer limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutboundJobQueuedResponse sendMessage(
                List<OutboundBubble> bubbles,
                Boolean markRead,
                Double patience,
                Double holdInChatSec,
                Double offlineDelaySec,
                Double typingCreditSec,
                Double readingPauseSec,
                Double mediaIngestionSpeed) {
            if (throwTakeoverOnSend) {
                calls.add("send_takeover");
                throw TgCadenceToolException.fromToolErrorText("send_message", "[human_takeover_active] owner replied");
            }
            calls.add("send:" + bubbles.stream().map(OutboundBubble::text).toList()
                    + ":markRead=" + markRead + ":patience=" + patience);
            return new OutboundJobQueuedResponse("queued", "job-stall-1", 0);
        }

        @Override
        public OutboundJobQueuedResponse sendReaction(
                long msgId,
                String emoji,
                Boolean markRead,
                Double patience,
                Double holdInChatSec,
                Double offlineDelaySec,
                Double readingPauseSec,
                Double mediaIngestionSpeed) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutboundJobQueuedResponse sendSticker(
                String stickerId,
                Long replyToMsgId,
                Boolean markRead,
                Double patience,
                Double holdInChatSec,
                Double offlineDelaySec,
                Double readingPauseSec,
                Double mediaIngestionSpeed) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutboundJobQueuedResponse editMessage(long msgId, String text) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutboundJobQueuedResponse deleteMessage(long msgId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutboundJobQueuedResponse markAsRead(
                long upToMsgId,
                Double holdInChatSec,
                Double offlineDelaySec,
                Boolean startTyping,
                Double typingDelaySec,
                Double mediaIngestionSpeed) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            if (throwTakeoverOnCancel) {
                throw TgCadenceToolException.fromToolErrorText("cancel_outbound_jobs", "[human_takeover_active] active");
            }
            calls.add("cancel:" + reason);
            return new CancelOutboundJobsResponse("cancelled", 1L, 1, false);
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            String status = jobStatuses.isEmpty() ? defaultStatus : jobStatuses.poll();
            calls.add("status:" + jobId + "->" + status);
            return new OutboundJobRecord(
                    jobId, 1L, "send_message", List.of(), null, null, false, 1.0, status, List.of(), null, 0L, 0L);
        }

        @Override
        public void close() {}
    }
}
