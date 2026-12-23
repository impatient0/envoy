package com.impatient0.envoy.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.admin.livemonitor.LiveContactControlService;
import com.impatient0.envoy.admin.livemonitor.LiveContactMessagesService;
import com.impatient0.envoy.admin.livemonitor.LiveContactQueryService;
import com.impatient0.envoy.admin.livemonitor.dto.ActiveChatSummary;
import com.impatient0.envoy.admin.livemonitor.dto.ActiveDirectiveSummary;
import com.impatient0.envoy.admin.livemonitor.dto.CancelTurnResult;
import com.impatient0.envoy.admin.livemonitor.dto.ClearTakeoverBlackoutResult;
import com.impatient0.envoy.admin.livemonitor.dto.ComposeHoldResult;
import com.impatient0.envoy.admin.livemonitor.dto.ConnectorLiveState;
import com.impatient0.envoy.admin.livemonitor.dto.ContactLiveSnapshot;
import com.impatient0.envoy.admin.livemonitor.dto.ContactMessagesPage;
import com.impatient0.envoy.admin.livemonitor.dto.ForceWakeResult;
import com.impatient0.envoy.admin.livemonitor.dto.ForceWakeSource;
import com.impatient0.envoy.admin.livemonitor.dto.GlobalLiveSummary;
import com.impatient0.envoy.admin.livemonitor.dto.LiveChatMessage;
import com.impatient0.envoy.admin.livemonitor.dto.LiveContactState;
import com.impatient0.envoy.admin.livemonitor.dto.MediaEnrichment;
import com.impatient0.envoy.admin.livemonitor.dto.PendingDraftSummary;
import com.impatient0.envoy.admin.livemonitor.dto.PendingWakeSummary;
import com.impatient0.envoy.admin.livemonitor.dto.SendHumanMessageResult;
import com.impatient0.envoy.admin.livemonitor.dto.SessionEvictResult;
import com.impatient0.envoy.admin.livemonitor.dto.TurnDecisionSummary;
import com.impatient0.envoy.admin.livemonitor.dto.WakeClampReason;
import com.impatient0.envoy.admin.livemonitor.dto.WarmSessionSummary;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mission.ContactControlService;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.testsupport.AdminTestFixtures;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Characterization tests pinning the exact JSON wire contract of every live-monitor
 * {@code /admin/api/**} response and SSE event payload (AGENTS.md Governed Contract Boundaries).
 */
@WebMvcTest({
        AdminAuthController.class,
        AdminLiveMonitorController.class,
        AdminContactsController.class,
        AdminExceptionHandler.class
})
@Import({
        AdminLiveMonitorJsonContractTest.MockBeans.class,
        AdminTestFixtures.WebMvcSupportConfiguration.class,
        AdminConfiguration.class
})
@TestPropertySource(properties = {
        "envoy.admin.token=test-admin-secret",
        "envoy.admin.ui-enabled=false",
        "envoy.admin.cookie-secure=auto",
        "envoy.admin.session-ttl=1h"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AdminLiveMonitorJsonContractTest {

    private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");
    private static final String ADMIN_TOKEN = "test-admin-secret";
    private static final String BEARER = "Bearer " + ADMIN_TOKEN;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private LiveContactQueryService liveContactQueryService;

    @Autowired
    private LiveContactMessagesService liveContactMessagesService;

    @Autowired
    private LiveContactControlService liveContactControlService;

    @Autowired
    private LiveMonitorSseHub liveMonitorSseHub;

    @Autowired
    private LiveMonitorEventBus liveMonitorEventBus;

    @Autowired
    private JsonMapper jsonMapper;

    @TestConfiguration
    static class MockBeans {

        @Bean
        @Primary
        Clock testClock() {
            return new Clock() {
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
                    return NOW;
                }
            };
        }

        @Bean
        LiveContactQueryService liveContactQueryService() {
            return mock(LiveContactQueryService.class);
        }

        @Bean
        LiveContactMessagesService liveContactMessagesService() {
            return mock(LiveContactMessagesService.class);
        }

        @Bean
        LiveContactControlService liveContactControlService() {
            return mock(LiveContactControlService.class);
        }

        @Bean
        ContactControlService contactControlService() {
            return mock(ContactControlService.class);
        }

        @Bean
        ContactSettingsService contactSettingsService() {
            return mock(ContactSettingsService.class);
        }

        @Bean
        PolicyOverrideService policyOverrideService() {
            return mock(PolicyOverrideService.class);
        }

        @Bean
        PolicyCatalogProvider policyCatalogProvider() {
            return mock(CompositePolicyCatalogProvider.class);
        }

        @Bean
        LastPromptSnapshotStore lastPromptSnapshotStore() {
            return RunnerFixtures.lastPromptSnapshotStore();
        }
    }

    @BeforeEach
    void setUp() {
        reset(liveContactQueryService, liveContactMessagesService, liveContactControlService);
    }

    @Test
    void pinsGlobalLiveSummaryFullAndMinimalJson() throws Exception {
        PendingWakeSummary wake = new PendingWakeSummary(
                7L,
                201L,
                "incoming_burst",
                "normal",
                NOW.plusSeconds(300),
                NOW.plusSeconds(30),
                true,
                NOW.minusSeconds(10),
                WakeClampReason.BOTH);
        PendingDraftSummary draft = new PendingDraftSummary(
                "draft-1",
                201L,
                List.of("hey", "running late"),
                "check tone",
                99L,
                NOW.minusSeconds(5));
        ActiveChatSummary activeChat = new ActiveChatSummary(
                201L,
                List.of("friend", "vip"),
                "friend",
                "shadow_draft",
                "autonomous",
                true,
                false,
                "manual check",
                LiveContactState.ACTIVE_TURN,
                true,
                1,
                new ChatActivityTracker.ActiveTurnPhase(
                        ChatActivityTracker.TurnPhaseKind.CALLING_LLM, 2, "send_message", NOW),
                new IncomingBurstSettler.PendingBurstSnapshot(
                        201L, 2, NOW.minusSeconds(10), NOW, NOW.plusSeconds(5), NOW.plusSeconds(3), true),
                wake.wakeAt(),
                true,
                1,
                1,
                2,
                true,
                0.78,
                "noop_reason",
                NOW.minusSeconds(30),
                "transient_err",
                NOW.minusSeconds(20),
                "Preempted by newer peer message",
                NOW.minusSeconds(5),
                true,
                true,
                "typing",
                true,
                14.5,
                true,
                NOW.plusSeconds(120),
                "draft");

        when(liveContactQueryService.getGlobalLiveSummary()).thenReturn(
                new GlobalLiveSummary(NOW, List.of(activeChat), List.of(wake), List.of(draft)));

        String expectedFull = """
                {
                  "timestamp": "2026-12-06T12:00:00Z",
                  "active_chats": [
                    {
                      "chat_id": 201,
                      "tags": ["friend", "vip"],
                      "policy_profile": "friend",
                      "policy_mode": "shadow_draft",
                      "effective_mode": "autonomous",
                      "temporary_autonomy_active": true,
                      "autonomy_paused": false,
                      "autonomy_paused_reason": "manual check",
                      "state": "active_turn",
                      "active_turn": true,
                      "pending_coordinator_count": 1,
                      "active_phase": {
                        "phase": "CALLING_LLM",
                        "round": 2,
                        "tool_name": "send_message",
                        "started_at": "2026-12-06T12:00:00Z"
                      },
                      "pending_burst": {
                        "chat_id": 201,
                        "message_count": 2,
                        "earliest_at": "2026-12-06T11:59:50Z",
                        "latest_at": "2026-12-06T12:00:00Z",
                        "scheduled_settle_at": "2026-12-06T12:00:05Z",
                        "typing_expires_at": "2026-12-06T12:00:03Z",
                        "extended_by_typing": true
                      },
                      "next_pending_wake_at": "2026-12-06T12:05:00Z",
                      "next_wake_quiet_hours_clamped": true,
                      "pending_wake_count": 1,
                      "pending_draft_count": 1,
                      "active_directive_count": 2,
                      "warm_session": true,
                      "focus": 0.78,
                      "last_noop_reason": "noop_reason",
                      "last_noop_at": "2026-12-06T11:59:30Z",
                      "last_error": "transient_err",
                      "last_error_at": "2026-12-06T11:59:40Z",
                      "last_interruption": "Preempted by newer peer message",
                      "last_interruption_at": "2026-12-06T11:59:55Z",
                      "daemon_in_chat": true,
                      "daemon_typing": true,
                      "motor_phase": "typing",
                      "sending_outbound": true,
                      "viewport_hold_remaining_sec": 14.5,
                      "composing_hold_active": true,
                      "takeover_blackout_until": "2026-12-06T12:02:00Z",
                      "takeover_blackout_reason": "draft"
                    }
                  ],
                  "pending_wakes": [
                    {
                      "id": 7,
                      "chat_id": 201,
                      "reason": "incoming_burst",
                      "urgency": "normal",
                      "wake_at": "2026-12-06T12:05:00Z",
                      "raw_wake_at": "2026-12-06T12:00:30Z",
                      "quiet_hours_clamped": true,
                      "created_at": "2026-12-06T11:59:50Z",
                      "clamp_reason": "both"
                    }
                  ],
                  "pending_drafts": [
                    {
                      "draft_id": "draft-1",
                      "chat_id": 201,
                      "bubbles": ["hey", "running late"],
                      "notes": "check tone",
                      "trigger_msg_id": 99,
                      "created_at": "2026-12-06T11:59:55Z"
                    }
                  ]
                }
                """;

        mockMvc.perform(get("/admin/api/live/summary").header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk())
                .andExpect(content().json(expectedFull, JsonCompareMode.STRICT));

        // Minimal variant verifies @JsonInclude(NON_NULL) omits null optional fields.
        ActiveChatSummary minimalChat = new ActiveChatSummary(
                202L,
                List.of(),
                "default",
                "autonomous",
                "autonomous",
                false,
                false,
                null,
                LiveContactState.IDLE,
                false,
                0,
                null,
                null,
                null,
                false,
                0,
                0,
                0,
                false,
                0.25,
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                false,
                null,
                false,
                null,
                false,
                null,
                null);
        when(liveContactQueryService.getGlobalLiveSummary()).thenReturn(
                new GlobalLiveSummary(NOW, List.of(minimalChat), List.of(), List.of()));

        String expectedMinimal = """
                {
                  "timestamp": "2026-12-06T12:00:00Z",
                  "active_chats": [
                    {
                      "chat_id": 202,
                      "tags": [],
                      "policy_profile": "default",
                      "policy_mode": "autonomous",
                      "effective_mode": "autonomous",
                      "temporary_autonomy_active": false,
                      "autonomy_paused": false,
                      "state": "idle",
                      "active_turn": false,
                      "pending_coordinator_count": 0,
                      "next_wake_quiet_hours_clamped": false,
                      "pending_wake_count": 0,
                      "pending_draft_count": 0,
                      "active_directive_count": 0,
                      "warm_session": false,
                      "focus": 0.25,
                      "daemon_in_chat": false,
                      "daemon_typing": false,
                      "sending_outbound": false,
                      "composing_hold_active": false
                    }
                  ],
                  "pending_wakes": [],
                  "pending_drafts": []
                }
                """;

        mockMvc.perform(get("/admin/api/live/summary").header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk())
                .andExpect(content().json(expectedMinimal, JsonCompareMode.STRICT));
    }

    @Test
    void pinsContactLiveSnapshotReachableAndDegradedJson() throws Exception {
        ContactLiveSnapshot full = buildFullContactLiveSnapshot(201L);
        when(liveContactQueryService.getContactLive(201L)).thenReturn(full);

        mockMvc.perform(get("/admin/api/contacts/201/live").header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk())
                .andExpect(content().json(EXPECTED_FULL_LIVE_SNAPSHOT_JSON, JsonCompareMode.STRICT));

        ContactLiveSnapshot degraded = new ContactLiveSnapshot(
                201L,
                NOW,
                false,
                List.of(),
                "default",
                "autonomous",
                "autonomous",
                false,
                null,
                null,
                false,
                null,
                null,
                0.5,
                LiveContactState.IDLE,
                false,
                0,
                null,
                new FocusPacingEngine.FocusSnapshot(0.2, 5.0, 45.0, 10.0),
                null,
                false,
                null,
                false,
                null,
                List.of(),
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                new ConnectorLiveState(
                        false,
                        "tg-cadence connector unreachable",
                        null,
                        null,
                        null,
                        null,
                        false,
                        0,
                        false,
                        null,
                        false,
                        null,
                        null,
                        null,
                        false,
                        null,
                        null,
                        null),
                null,
                null);
        when(liveContactQueryService.getContactLive(201L)).thenReturn(degraded);

        String expectedDegraded = """
                {
                  "chat_id": 201,
                  "timestamp": "2026-12-06T12:00:00Z",
                  "configured": false,
                  "tags": [],
                  "policy_profile": "default",
                  "policy_mode": "autonomous",
                  "effective_mode": "autonomous",
                  "temporary_autonomy_active": false,
                  "autonomy_paused": false,
                  "typing_patience_baseline": 0.5,
                  "state": "idle",
                  "active_turn": false,
                  "pending_coordinator_count": 0,
                  "focus": {
                    "focus": 0.2,
                    "min_pickup_sec": 5.0,
                    "max_pickup_sec": 45.0,
                    "expected_hold_sec": 10.0
                  },
                  "peer_typing": false,
                  "composing_hold_active": false,
                  "pending_wakes": [],
                  "pending_drafts": [],
                  "active_directives": [],
                  "recent_decisions": [],
                  "recent_events": [],
                  "prompt_snapshot_available": false,
                  "connector": {
                    "reachable": false,
                    "error": "tg-cadence connector unreachable",
                    "is_typing": false,
                    "unread_count": 0,
                    "daemon_in_chat": false,
                    "human_active_in_chat_recently": false,
                    "daemon_typing": false
                  }
                }
                """;

        mockMvc.perform(get("/admin/api/contacts/201/live").header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk())
                .andExpect(content().json(expectedDegraded, JsonCompareMode.STRICT));
    }

    @Test
    void pinsSseStreamEventPayloadsExactJson() throws Exception {
        ContactLiveSnapshot snapshot = buildFullContactLiveSnapshot(201L);
        when(liveContactQueryService.getContactLive(201L)).thenReturn(snapshot);
        when(liveContactQueryService.getContactLiveSnapshotCached(201L)).thenReturn(snapshot);

        MvcResult asyncResult = mockMvc.perform(get("/admin/api/contacts/201/live/stream")
                        .header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(request().asyncStarted())
                .andReturn();

        liveMonitorEventBus.publishMessagesHint(201L, 906L);
        liveMonitorEventBus.publishSnapshotChanged(201L);
        Thread.sleep(220);
        liveMonitorSseHub.emitHeartbeatNow();
        liveMonitorSseHub.completeAll();

        MvcResult completed = mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn();

        List<SseFrame> frames = parseSseFrames(completed.getResponse().getContentAsString());
        assertThat(frames).extracting(SseFrame::event)
                .contains("live_snapshot", "messages_hint", "heartbeat");

        JsonNode expectedSnapshotNode = jsonMapper.readTree(EXPECTED_FULL_LIVE_SNAPSHOT_JSON);
        List<SseFrame> snapshotFrames = frames.stream()
                .filter(f -> "live_snapshot".equals(f.event()))
                .toList();
        assertThat(snapshotFrames).hasSizeGreaterThanOrEqualTo(2);
        for (SseFrame frame : snapshotFrames) {
            assertThat(jsonMapper.readTree(frame.data())).isEqualTo(expectedSnapshotNode);
        }

        SseFrame hintFrame = frames.stream()
                .filter(f -> "messages_hint".equals(f.event()))
                .findFirst()
                .orElseThrow();
        assertThat(jsonMapper.readTree(hintFrame.data()))
                .isEqualTo(jsonMapper.readTree("{\"latest_msg_id\":906}"));

        SseFrame heartbeatFrame = frames.stream()
                .filter(f -> "heartbeat".equals(f.event()))
                .findFirst()
                .orElseThrow();
        assertThat(jsonMapper.readTree(heartbeatFrame.data()))
                .isEqualTo(jsonMapper.readTree("{\"timestamp\":\"2026-12-06T12:00:00Z\"}"));
    }

    @Test
    void pinsContactMessagesPageJson() throws Exception {
        OutboundJobRecord outboundJob = new OutboundJobRecord(
                "job-1",
                301L,
                "send_message",
                List.of(new OutboundBubble("on my way", 41L)),
                Map.of("hold_in_chat_sec", 12),
                41L,
                true,
                0.6,
                "typing",
                List.of(42L),
                null,
                1796558380L,
                1796558395L);
        AbortedDraftSummary abortedDraft = new AbortedDraftSummary(
                "job-0", "aborted_new_message", List.of("first"), List.of("second"));
        LiveChatMessage message = new LiveChatMessage(
                41L,
                301L,
                false,
                "peer",
                "check this voice note",
                "voice",
                new MediaMetadata(6.5, "note.ogg", "audio/ogg", null, 12345L, null, null, null),
                40L,
                1796558370L,
                1796558375L,
                null,
                List.of(new MessageReaction("👍", 1, true)),
                1796558371L,
                new MediaEnrichment(
                        "voice",
                        "audio/ogg",
                        6.5,
                        "see you at seven",
                        "casual",
                        "voice summary",
                        "extracted text"));

        ContactMessagesPage page = new ContactMessagesPage(
                301L,
                "Bob",
                "bob_tg",
                1,
                true,
                1796558390L,
                true,
                1796558360L,
                true,
                40L,
                42L,
                outboundJob,
                abortedDraft,
                List.of(message),
                1796558405L);
        when(liveContactMessagesService.getContactMessages(301L, null, null, null)).thenReturn(page);

        String expected = """
                {
                  "chat_id": 301,
                  "display_name": "Bob",
                  "username": "bob_tg",
                  "unread_count": 1,
                  "daemon_in_chat": true,
                  "last_daemon_in_chat_at": 1796558390,
                  "human_active_in_chat_recently": true,
                  "last_human_message_at": 1796558360,
                  "has_more": true,
                  "next_before_msg_id": 40,
                  "next_after_msg_id": 42,
                  "active_outbound_job": {
                    "job_id": "job-1",
                    "chat_id": 301,
                    "job_type": "send_message",
                    "bubbles": [
                      {
                        "text": "on my way",
                        "reply_to_msg_id": 41
                      }
                    ],
                    "payload": {
                      "hold_in_chat_sec": 12
                    },
                    "up_to_msg_id": 41,
                    "mark_read": true,
                    "patience": 0.6,
                    "status": "typing",
                    "sent_msg_ids": [42],
                    "error": null,
                    "created_at": 1796558380,
                    "updated_at": 1796558395
                  },
                  "last_aborted_draft": {
                    "job_id": "job-0",
                    "status": "aborted_new_message",
                    "sent_bubbles": ["first"],
                    "unsent_bubbles": ["second"]
                  },
                  "messages": [
                    {
                      "msg_id": 41,
                      "sender_id": 301,
                      "is_outgoing": false,
                      "origin": "peer",
                      "text": "check this voice note",
                      "media_type": "voice",
                      "media_meta": {
                        "duration_sec": 6.5,
                        "file_name": "note.ogg",
                        "mime_type": "audio/ogg",
                        "sticker_emoji": null,
                        "size_bytes": 12345,
                        "sticker_id": null,
                        "sticker_set_name": null,
                        "sticker_animated": null
                      },
                      "reply_to_msg_id": 40,
                      "timestamp": 1796558370,
                      "edited_at": 1796558375,
                      "reactions": [
                        {
                          "emoji": "👍",
                          "count": 1,
                          "chosen": true
                        }
                      ],
                      "ingested_at": 1796558371,
                      "media_enrichment": {
                        "media_type": "voice",
                        "mime_type": "audio/ogg",
                        "duration_sec": 6.5,
                        "transcript": "see you at seven",
                        "tone_note": "casual",
                        "summary_text": "voice summary",
                        "extracted_text": "extracted text"
                      }
                    }
                  ],
                  "human_takeover_until": 1796558405
                }
                """;

        mockMvc.perform(get("/admin/api/contacts/301/messages").header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk())
                .andExpect(content().json(expected, JsonCompareMode.STRICT));
    }

    @Test
    void pinsControlActionAndConflictResponseJson() throws Exception {
        // POST /wake (with wake_id)
        when(liveContactControlService.forceWake(401L, null))
                .thenReturn(new ForceWakeResult(401L, true, ForceWakeSource.PENDING_WAKE, 12L, false));
        mockMvc.perform(post("/admin/api/contacts/401/wake").header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {
                          "chat_id": 401,
                          "dispatched": true,
                          "source": "pending_wake",
                          "wake_id": 12,
                          "steering_hint_applied": false
                        }
                        """, JsonCompareMode.STRICT));

        // POST /wake (without wake_id, with steering_hint)
        when(liveContactControlService.forceWake(401L, "confirm 7pm"))
                .thenReturn(new ForceWakeResult(401L, true, ForceWakeSource.PROACTIVE_TURN, null, true));
        mockMvc.perform(post("/admin/api/contacts/401/wake")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"steering_hint\":\"confirm 7pm\"}"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {
                          "chat_id": 401,
                          "dispatched": true,
                          "source": "proactive_turn",
                          "steering_hint_applied": true
                        }
                        """, JsonCompareMode.STRICT));

        // POST /wake -> 409 Conflict envelope
        doThrow(new AdminConflictException(
                        LiveContactControlService.CODE_COMPOSING_HOLD_ACTIVE,
                        "Cannot wake chat_id=402: a Dashboard composing hold is active"))
                .when(liveContactControlService)
                .forceWake(402L, null);
        mockMvc.perform(post("/admin/api/contacts/402/wake").header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isConflict())
                .andExpect(content().json("""
                        {
                          "error": "Cannot wake chat_id=402: a Dashboard composing hold is active",
                          "code": "composing_hold_active"
                        }
                        """, JsonCompareMode.STRICT));

        // POST /cancel-turn (no error)
        when(liveContactControlService.cancelTurn(401L, true))
                .thenReturn(new CancelTurnResult(401L, true, 2, true, true, null));
        mockMvc.perform(post("/admin/api/contacts/401/cancel-turn").header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {
                          "chat_id": 401,
                          "cancelled_burst": true,
                          "cancelled_wakes": 2,
                          "cancelled_in_flight_turn": true,
                          "cancelled_outbound_job": true
                        }
                        """, JsonCompareMode.STRICT));

        // POST /cancel-turn (with outbound_cancel_error)
        when(liveContactControlService.cancelTurn(401L, true))
                .thenReturn(new CancelTurnResult(
                        401L, false, 0, false, false, "connector unreachable"));
        mockMvc.perform(post("/admin/api/contacts/401/cancel-turn").header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {
                          "chat_id": 401,
                          "cancelled_burst": false,
                          "cancelled_wakes": 0,
                          "cancelled_in_flight_turn": false,
                          "cancelled_outbound_job": false,
                          "outbound_cancel_error": "connector unreachable"
                        }
                        """, JsonCompareMode.STRICT));

        // POST /compose-hold (active=true and active=false)
        when(liveContactControlService.setComposeHold(401L, true))
                .thenReturn(new ComposeHoldResult(401L, true, NOW.plusSeconds(30), 30L, true));
        mockMvc.perform(post("/admin/api/contacts/401/compose-hold")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":true}"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {
                          "chat_id": 401,
                          "active": true,
                          "expires_at": "2026-12-06T12:00:30Z",
                          "ttl_sec": 30,
                          "cancelled_in_flight_turn": true
                        }
                        """, JsonCompareMode.STRICT));

        when(liveContactControlService.setComposeHold(401L, false))
                .thenReturn(new ComposeHoldResult(401L, false, null, 0L, false));
        mockMvc.perform(post("/admin/api/contacts/401/compose-hold")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {
                          "chat_id": 401,
                          "active": false,
                          "ttl_sec": 0,
                          "cancelled_in_flight_turn": false
                        }
                        """, JsonCompareMode.STRICT));

        // POST /send-human
        when(liveContactControlService.sendHumanMessage(401L, "Jumping in!", 42L, false))
                .thenReturn(new SendHumanMessageResult(
                        401L, 99L, 1795975950L, "human", 1, true, 1, true));
        mockMvc.perform(post("/admin/api/contacts/401/send-human")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Jumping in!\",\"reply_to_msg_id\":42,\"mark_read\":false}"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {
                          "chat_id": 401,
                          "msg_id": 99,
                          "timestamp": 1795975950,
                          "origin": "human",
                          "cancelled_jobs": 1,
                          "cancelled_burst": true,
                          "cancelled_wakes": 1,
                          "auto_unpaused": true
                        }
                        """, JsonCompareMode.STRICT));

        // DELETE /session
        when(liveContactControlService.evictSession(401L))
                .thenReturn(new SessionEvictResult(401L, true));
        mockMvc.perform(delete("/admin/api/contacts/401/session").header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {
                          "chat_id": 401,
                          "evicted": true
                        }
                        """, JsonCompareMode.STRICT));

        // DELETE /takeover-blackout (on AdminContactsController)
        when(liveContactControlService.clearTakeoverBlackout(401L))
                .thenReturn(new ClearTakeoverBlackoutResult(401L, true, 2));
        mockMvc.perform(delete("/admin/api/contacts/401/takeover-blackout")
                        .header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {
                          "chat_id": 401,
                          "cleared": true,
                          "reclamped_wakes": 2
                        }
                        """, JsonCompareMode.STRICT));
    }

    private static ContactLiveSnapshot buildFullContactLiveSnapshot(long chatId) {
        OutboundJobRecord job = new OutboundJobRecord(
                "job-9",
                chatId,
                "send_message",
                List.of(new OutboundBubble("sure", 50L)),
                Map.of("hold_in_chat_sec", 15),
                50L,
                true,
                0.55,
                "typing",
                List.of(),
                null,
                1796558390L,
                1796558395L);
        AbortedDraftSummary aborted = new AbortedDraftSummary(
                "job-8", "aborted_new_message", List.of(), List.of("never mind"));
        ConnectorLiveState connector = new ConnectorLiveState(
                true,
                null,
                "Alice",
                "alice_tg",
                "online",
                1796558300L,
                true,
                2,
                true,
                1796558350L,
                false,
                1796550000L,
                job,
                aborted,
                true,
                "typing",
                22.5,
                1796558410L);
        return new ContactLiveSnapshot(
                chatId,
                NOW,
                true,
                List.of("friend"),
                "friend",
                "autonomous",
                "autonomous",
                false,
                "autonomous",
                "ext-alice",
                false,
                "none",
                NOW.minusSeconds(600),
                0.55,
                LiveContactState.ACTIVE_TURN,
                true,
                1,
                new ChatActivityTracker.ActiveTurnPhase(
                        ChatActivityTracker.TurnPhaseKind.CALLING_LLM, 1, "send_message", NOW),
                new FocusPacingEngine.FocusSnapshot(0.65, 2.0, 15.0, 18.0),
                new IncomingBurstSettler.PendingBurstSnapshot(
                        chatId, 2, NOW.minusSeconds(10), NOW, NOW.plusSeconds(5), NOW.plusSeconds(3), false),
                true,
                NOW.plusSeconds(3),
                true,
                NOW.plusSeconds(30),
                List.of(new PendingWakeSummary(
                        7L,
                        chatId,
                        "incoming_burst",
                        "normal",
                        NOW.plusSeconds(300),
                        NOW.plusSeconds(30),
                        true,
                        NOW.minusSeconds(10),
                        WakeClampReason.QUIET_HOURS)),
                new WarmSessionSummary(
                        "sess-" + chatId, NOW.minusSeconds(60), NOW.plusSeconds(300), 2, 1000, 1400, 50L, false),
                List.of(new PendingDraftSummary(
                        "draft-1", chatId, List.of("hey"), "note", 50L, NOW.minusSeconds(5))),
                List.of(new ActiveDirectiveSummary(
                        "dir-1",
                        "mission-1",
                        "ask about Friday",
                        "peer confirms time",
                        false,
                        false,
                        true,
                        NOW.plusSeconds(3600),
                        NOW.minusSeconds(120))),
                List.of(new TurnDecisionSummary(
                        1L,
                        "sess-" + chatId,
                        "friend",
                        "kimi-k3",
                        "5m",
                        "write_batch",
                        List.of("send_reaction", "send_message"),
                        200,
                        30,
                        0,
                        150,
                        12,
                        1,
                        0.002,
                        0.2,
                        450L,
                        0.65,
                        18.0,
                        "normal",
                        0.55,
                        false,
                        NOW)),
                List.of(new ChatActivityTracker.TurnEvent(
                        ChatActivityTracker.TurnEventKind.INTERRUPTION,
                        "peer_preempted",
                        "Preempted by newer peer message",
                        NOW.minusSeconds(5))),
                true,
                "no_reply_needed",
                NOW.minusSeconds(90),
                "timeout",
                NOW.minusSeconds(80),
                "Preempted by newer peer message",
                NOW.minusSeconds(5),
                connector,
                NOW.plusSeconds(120),
                "manual_send");
    }

    private static final String EXPECTED_FULL_LIVE_SNAPSHOT_JSON = """
            {
              "chat_id": 201,
              "timestamp": "2026-12-06T12:00:00Z",
              "configured": true,
              "tags": ["friend"],
              "policy_profile": "friend",
              "policy_mode": "autonomous",
              "effective_mode": "autonomous",
              "temporary_autonomy_active": false,
              "mode_override": "autonomous",
              "external_peer_id": "ext-alice",
              "autonomy_paused": false,
              "autonomy_paused_reason": "none",
              "paused_at": "2026-12-06T11:50:00Z",
              "typing_patience_baseline": 0.55,
              "state": "active_turn",
              "active_turn": true,
              "pending_coordinator_count": 1,
              "active_phase": {
                "phase": "CALLING_LLM",
                "round": 1,
                "tool_name": "send_message",
                "started_at": "2026-12-06T12:00:00Z"
              },
              "focus": {
                "focus": 0.65,
                "min_pickup_sec": 2.0,
                "max_pickup_sec": 15.0,
                "expected_hold_sec": 18.0
              },
              "pending_burst": {
                "chat_id": 201,
                "message_count": 2,
                "earliest_at": "2026-12-06T11:59:50Z",
                "latest_at": "2026-12-06T12:00:00Z",
                "scheduled_settle_at": "2026-12-06T12:00:05Z",
                "typing_expires_at": "2026-12-06T12:00:03Z",
                "extended_by_typing": false
              },
              "peer_typing": true,
              "peer_typing_expires_at": "2026-12-06T12:00:03Z",
              "composing_hold_active": true,
              "composing_hold_expires_at": "2026-12-06T12:00:30Z",
              "pending_wakes": [
                {
                  "id": 7,
                  "chat_id": 201,
                  "reason": "incoming_burst",
                  "urgency": "normal",
                  "wake_at": "2026-12-06T12:05:00Z",
                  "raw_wake_at": "2026-12-06T12:00:30Z",
                  "quiet_hours_clamped": true,
                  "created_at": "2026-12-06T11:59:50Z",
                  "clamp_reason": "quiet_hours"
                }
              ],
              "warm_session": {
                "session_key": "sess-201",
                "last_active_at": "2026-12-06T11:59:00Z",
                "expires_at": "2026-12-06T12:05:00Z",
                "turn_count": 2,
                "wake_baseline_tokens": 1000,
                "estimated_tokens": 1400,
                "last_reconciled_msg_id": 50,
                "expired": false
              },
              "pending_drafts": [
                {
                  "draft_id": "draft-1",
                  "chat_id": 201,
                  "bubbles": ["hey"],
                  "notes": "note",
                  "trigger_msg_id": 50,
                  "created_at": "2026-12-06T11:59:55Z"
                }
              ],
              "active_directives": [
                {
                  "directive_id": "dir-1",
                  "mission_id": "mission-1",
                  "instruction": "ask about Friday",
                  "definition_of_done": "peer confirms time",
                  "one_shot": false,
                  "wrap_up_only": false,
                  "temporary_autonomy": true,
                  "deadline_at": "2026-12-06T13:00:00Z",
                  "created_at": "2026-12-06T11:58:00Z"
                }
              ],
              "recent_decisions": [
                {
                  "id": 1,
                  "session_key": "sess-201",
                  "policy_profile": "friend",
                  "model": "kimi-k3",
                  "cache_ttl": "5m",
                  "terminal_action": "write_batch",
                  "executed_actions": ["send_reaction", "send_message"],
                  "input_tokens": 200,
                  "output_tokens": 30,
                  "cache_creation_input_tokens": 0,
                  "cache_read_input_tokens": 150,
                  "reasoning_tokens": 12,
                  "tool_rounds": 1,
                  "cost_usd": 0.002,
                  "cost_rub": 0.2,
                  "latency_ms": 450,
                  "focus_after": 0.65,
                  "hold_in_chat_sec": 18.0,
                  "pacing_dwell": "normal",
                  "pacing_patience": 0.55,
                  "pacing_llm_classified": false,
                  "created_at": "2026-12-06T12:00:00Z"
                }
              ],
              "recent_events": [
                {
                  "kind": "interruption",
                  "code": "peer_preempted",
                  "message": "Preempted by newer peer message",
                  "at": "2026-12-06T11:59:55Z"
                }
              ],
              "prompt_snapshot_available": true,
              "last_noop_reason": "no_reply_needed",
              "last_noop_at": "2026-12-06T11:58:30Z",
              "last_error": "timeout",
              "last_error_at": "2026-12-06T11:58:40Z",
              "last_interruption": "Preempted by newer peer message",
              "last_interruption_at": "2026-12-06T11:59:55Z",
              "connector": {
                "reachable": true,
                "display_name": "Alice",
                "username": "alice_tg",
                "online_status": "online",
                "last_seen": 1796558300,
                "is_typing": true,
                "unread_count": 2,
                "daemon_in_chat": true,
                "last_daemon_in_chat_at": 1796558350,
                "human_active_in_chat_recently": false,
                "last_human_message_at": 1796550000,
                "active_outbound_job": {
                  "job_id": "job-9",
                  "chat_id": 201,
                  "job_type": "send_message",
                  "bubbles": [
                    {
                      "text": "sure",
                      "reply_to_msg_id": 50
                    }
                  ],
                  "payload": {
                    "hold_in_chat_sec": 15
                  },
                  "up_to_msg_id": 50,
                  "mark_read": true,
                  "patience": 0.55,
                  "status": "typing",
                  "sent_msg_ids": [],
                  "error": null,
                  "created_at": 1796558390,
                  "updated_at": 1796558395
                },
                "last_aborted_draft": {
                  "job_id": "job-8",
                  "status": "aborted_new_message",
                  "sent_bubbles": [],
                  "unsent_bubbles": ["never mind"]
                },
                "daemon_typing": true,
                "motor_phase": "typing",
                "viewport_hold_remaining_sec": 22.5,
                "human_takeover_until": 1796558410
              },
              "takeover_blackout_until": "2026-12-06T12:02:00Z",
              "takeover_blackout_reason": "manual_send"
            }
            """;

    private record SseFrame(String event, String data) {}

    private static List<SseFrame> parseSseFrames(String raw) {
        List<SseFrame> frames = new ArrayList<>();
        for (String block : raw.split("\n\n")) {
            String event = null;
            StringBuilder data = new StringBuilder();
            for (String line : block.split("\n")) {
                if (line.startsWith("event:")) {
                    event = line.substring("event:".length()).strip();
                } else if (line.startsWith("data:")) {
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(line.substring("data:".length()).strip());
                }
            }
            if (event != null && !data.isEmpty()) {
                frames.add(new SseFrame(event, data.toString()));
            }
        }
        return frames;
    }
}
