package com.impatient0.envoy.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.mission.DraftResolutionService;
import com.impatient0.envoy.mission.LiveContactService;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@WebMvcTest({
        AdminAuthController.class,
        AdminLiveMonitorController.class,
        AdminDraftsController.class,
        AdminExceptionHandler.class
})
@Import({AdminConfiguration.class, AdminLiveMonitorControllerMockMvcTest.MockBeans.class})
@TestPropertySource(properties = {
        "envoy.admin.token=test-admin-secret",
        "envoy.admin.ui-enabled=false",
        "envoy.admin.cookie-secure=auto",
        "envoy.admin.session-ttl=1h"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AdminLiveMonitorControllerMockMvcTest {

    private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");
    private static final String ADMIN_TOKEN = "test-admin-secret";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private LiveContactService liveContactService;

    @Autowired
    private DraftResolutionService draftResolutionService;

    @Autowired
    private LiveMonitorSseHub liveMonitorSseHub;

    @Autowired
    private LiveMonitorEventBus liveMonitorEventBus;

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
        LiveContactService liveContactService() {
            return mock(LiveContactService.class);
        }

        @Bean
        DraftResolutionService draftResolutionService() {
            return mock(DraftResolutionService.class);
        }
    }

    @BeforeEach
    void setUp() {
        reset(liveContactService, draftResolutionService);
    }

    @Test
    void enforcesAuthAndCsrfForGetPostAndDeleteRoutes() throws Exception {
        // Unauthenticated requests -> 401
        mockMvc.perform(get("/admin/api/live/summary")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/admin/api/contacts/101/live")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/admin/api/contacts/101/messages")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/admin/api/contacts/101/wake")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/admin/api/contacts/101/cancel-turn")).andExpect(status().isUnauthorized());
        mockMvc.perform(delete("/admin/api/contacts/101/session")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/admin/api/drafts/d1/approve")).andExpect(status().isUnauthorized());
        mockMvc.perform(delete("/admin/api/drafts/d1")).andExpect(status().isUnauthorized());

        MvcResult login = mockMvc.perform(post("/admin/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookie = login.getResponse().getCookie(AdminSessionSigner.COOKIE_NAME);
        assertThat(cookie).isNotNull();

        // Cookie auth POST / DELETE without X-Envoy-Admin-Request: 1 -> 403
        mockMvc.perform(post("/admin/api/contacts/101/wake").cookie(cookie))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/admin/api/contacts/101/cancel-turn").cookie(cookie))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/admin/api/contacts/101/session").cookie(cookie))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/admin/api/drafts/d1/approve").cookie(cookie))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/admin/api/drafts/d1").cookie(cookie))
                .andExpect(status().isForbidden());

        verifyNoInteractions(liveContactService, draftResolutionService);

        // Cookie auth + CSRF header -> 200 on POST and DELETE
        when(liveContactService.forceWake(101L, null))
                .thenReturn(new LiveContactService.ForceWakeResult(101L, true, "proactive_turn", null, false));
        mockMvc.perform(post("/admin/api/contacts/101/wake")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dispatched").value(true));

        when(liveContactService.evictSession(101L))
                .thenReturn(new LiveContactService.SessionEvictResult(101L, true));
        mockMvc.perform(delete("/admin/api/contacts/101/session")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evicted").value(true));

        when(draftResolutionService.discardDraft("d1"))
                .thenReturn(new DraftResolutionService.DiscardDraftResult("d1", 101L, "discarded"));
        mockMvc.perform(delete("/admin/api/drafts/d1")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("discarded"));

        // Bearer auth -> 200 without CSRF header
        when(liveContactService.getGlobalLiveSummary())
                .thenReturn(new LiveContactService.GlobalLiveSummary(NOW, List.of(), List.of(), List.of()));
        mockMvc.perform(get("/admin/api/live/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timestamp").value("2026-12-06T12:00:00Z"));
    }

    @Test
    void servesGlobalSummaryAndPerContactLiveSnapshotIncludingDegradedConnector() throws Exception {
        LiveContactService.PendingWakeSummary wake = new LiveContactService.PendingWakeSummary(
                7L, 201L, "incoming_burst", "normal", NOW.plusSeconds(300), NOW.plusSeconds(30), true, NOW);
        LiveContactService.PendingDraftSummary draft = new LiveContactService.PendingDraftSummary(
                "draft-1", 201L, List.of("hey", "running late"), "check", 99L, NOW);
        LiveContactService.ActiveChatSummary activeChat = new LiveContactService.ActiveChatSummary(
                201L,
                List.of("friend"),
                "friend",
                "shadow_draft",
                false,
                null,
                "active_turn",
                true,
                1,
                new ChatActivityTracker.ActiveTurnPhase(
                        ChatActivityTracker.TurnPhaseKind.CALLING_LLM, 2, null, NOW),
                new IncomingBurstSettler.PendingBurstSnapshot(
                        201L, 2, NOW.minusSeconds(10), NOW, NOW.plusSeconds(5), null, false),
                wake.wakeAt(),
                true,
                1,
                1,
                1,
                true,
                0.78,
                null,
                null,
                null,
                null,
                "Preempted by newer peer message",
                NOW.minusSeconds(5));

        when(liveContactService.getGlobalLiveSummary()).thenReturn(
                new LiveContactService.GlobalLiveSummary(NOW, List.of(activeChat), List.of(wake), List.of(draft)));

        mockMvc.perform(get("/admin/api/live/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timestamp").value("2026-12-06T12:00:00Z"))
                .andExpect(jsonPath("$.active_chats[0].chat_id").value(201))
                .andExpect(jsonPath("$.active_chats[0].active_phase.phase").value("CALLING_LLM"))
                .andExpect(jsonPath("$.active_chats[0].active_phase.round").value(2))
                .andExpect(jsonPath("$.active_chats[0].last_interruption").value("Preempted by newer peer message"))
                .andExpect(jsonPath("$.pending_wakes[0].quiet_hours_clamped").value(true))
                .andExpect(jsonPath("$.pending_drafts[0].draft_id").value("draft-1"));

        // Healthy connector live snapshot
        LiveContactService.ContactLiveSnapshot healthyLive = sampleLiveSnapshot(
                201L,
                "in_chat_hold",
                new LiveContactService.ConnectorLiveState(
                        true,
                        null,
                        "Alice",
                        "alice_tg",
                        "online",
                        1796558300L,
                        false,
                        1,
                        true,
                        1796558350L,
                        false,
                        1796550000L,
                        new OutboundJobRecord(
                                "job-9", 201L, "send_message", List.of(new OutboundBubble("hi")), Map.of(),
                                50L, true, 0.7, "sending", List.of(), null, 1796558340L, 1796558350L),
                        new AbortedDraftSummary("job-8", "aborted", List.of("wait"), List.of("nvm"))));
        when(liveContactService.getContactLive(201L)).thenReturn(healthyLive);

        mockMvc.perform(get("/admin/api/contacts/201/live")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(201))
                .andExpect(jsonPath("$.state").value("in_chat_hold"))
                .andExpect(jsonPath("$.connector.reachable").value(true))
                .andExpect(jsonPath("$.connector.active_outbound_job.job_id").value("job-9"))
                .andExpect(jsonPath("$.connector.last_aborted_draft.job_id").value("job-8"))
                .andExpect(jsonPath("$.recent_decisions[0].terminal_action").value("send_message"))
                .andExpect(jsonPath("$.recent_decisions[0].executed_actions[0]").value("send_message"))
                .andExpect(jsonPath("$.last_interruption").value("Preempted by newer peer message"))
                .andExpect(jsonPath("$.recent_events[0].kind").value("interruption"))
                .andExpect(jsonPath("$.recent_events[0].code").value("peer_preempted"));

        // Connector unreachable still returns 200 OK with connector.reachable = false
        LiveContactService.ContactLiveSnapshot degradedLive = sampleLiveSnapshot(
                201L,
                "waiting_wake",
                new LiveContactService.ConnectorLiveState(
                        false, "tg-cadence offline", null, null, null, null,
                        false, 0, false, null, false, null, null, null));
        when(liveContactService.getContactLive(201L)).thenReturn(degradedLive);

        mockMvc.perform(get("/admin/api/contacts/201/live")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.connector.reachable").value(false))
                .andExpect(jsonPath("$.connector.error").value("tg-cadence offline"));

        // Non-positive chatId -> 400 Bad Request
        when(liveContactService.getContactLive(0L))
                .thenThrow(new IllegalArgumentException("chat_id must be a positive integer"));
        mockMvc.perform(get("/admin/api/contacts/0/live")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("chat_id must be a positive integer"));
    }

    @Test
    void proxiesStealthMessagesWithCursorsMediaEnrichmentValidationAndUpstreamErrors() throws Exception {
        LiveContactService.ContactMessagesPage page = new LiveContactService.ContactMessagesPage(
                301L,
                "Bob",
                "bob_tg",
                0,
                false,
                null,
                false,
                1796550000L,
                true,
                40L,
                55L,
                new OutboundJobRecord(
                        "job-1", 301L, "send_message", List.of(new OutboundBubble("on my way")), Map.of(),
                        55L, true, 0.5, "queued", List.of(), null, 1796558300L, 1796558300L),
                null,
                List.of(new LiveContactService.LiveChatMessage(
                        55L,
                        301L,
                        false,
                        "peer",
                        null,
                        "voice",
                        null,
                        null,
                        1796558290L,
                        null,
                        null,
                        List.of(),
                        1796558291L,
                        new LiveContactService.MediaEnrichment(
                                "voice", "audio/ogg", 4.5, "hey call me later", "casual", null, null))));

        when(liveContactService.getContactMessages(301L, null, null, null)).thenReturn(page);
        mockMvc.perform(get("/admin/api/contacts/301/messages")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(301))
                .andExpect(jsonPath("$.has_more").value(true))
                .andExpect(jsonPath("$.next_before_msg_id").value(40))
                .andExpect(jsonPath("$.next_after_msg_id").value(55))
                .andExpect(jsonPath("$.active_outbound_job.job_id").value("job-1"))
                .andExpect(jsonPath("$.messages[0].origin").value("peer"))
                .andExpect(jsonPath("$.messages[0].media_enrichment.transcript").value("hey call me later"));

        when(liveContactService.getContactMessages(301L, 15, 40L, 10L)).thenReturn(page);
        mockMvc.perform(get("/admin/api/contacts/301/messages")
                        .param("limit", "15")
                        .param("before_msg_id", "40")
                        .param("after_msg_id", "10")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk());
        verify(liveContactService).getContactMessages(301L, 15, 40L, 10L);

        // Invalid limit -> 400
        when(liveContactService.getContactMessages(301L, 101, null, null))
                .thenThrow(new IllegalArgumentException("limit must be between 1 and 100"));
        mockMvc.perform(get("/admin/api/contacts/301/messages")
                        .param("limit", "101")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("limit must be between 1 and 100"));

        // Non-numeric query param -> 400
        mockMvc.perform(get("/admin/api/contacts/301/messages")
                        .param("limit", "bad")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Invalid parameter 'limit'"));

        // Upstream connector error -> 502 Bad Gateway
        when(liveContactService.getContactMessages(301L, null, null, null))
                .thenThrow(TgCadenceToolException.fromToolErrorText("read_chat", "connection refused"));
        mockMvc.perform(get("/admin/api/contacts/301/messages")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void handlesForceWakeCancelTurnSessionEvictionAndAllConflictCodes() throws Exception {
        // Force wake with omitted body
        when(liveContactService.forceWake(401L, null))
                .thenReturn(new LiveContactService.ForceWakeResult(401L, true, "pending_wake", 12L, false));
        mockMvc.perform(post("/admin/api/contacts/401/wake")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("pending_wake"))
                .andExpect(jsonPath("$.wake_id").value(12))
                .andExpect(jsonPath("$.steering_hint_applied").value(false));

        // Force wake with steering hint
        when(liveContactService.forceWake(401L, "ask about Friday"))
                .thenReturn(new LiveContactService.ForceWakeResult(401L, true, "proactive_turn", null, true));
        mockMvc.perform(post("/admin/api/contacts/401/wake")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"steering_hint\":\"ask about Friday\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.steering_hint_applied").value(true));

        // Unknown field / malformed JSON / wrong field type on wake -> 400
        mockMvc.perform(post("/admin/api/contacts/401/wake")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"unexpected\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Unexpected request property 'unexpected'"));

        mockMvc.perform(post("/admin/api/contacts/401/wake")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"steering_hint\":123}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("steering_hint must be a string"));

        mockMvc.perform(post("/admin/api/contacts/401/wake")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Malformed JSON request body"));

        // Every ADR 0009 §3 conflict code maps to 409 Conflict with {"error","code"}
        List<String> conflictCodes = List.of(
                LiveContactService.CODE_CONTACT_IGNORED,
                LiveContactService.CODE_CONTACT_OBSERVE_ONLY,
                LiveContactService.CODE_CONTACT_PAUSED,
                LiveContactService.CODE_HUMAN_ACTIVE_RECENTLY,
                LiveContactService.CODE_TURN_ALREADY_RUNNING);
        for (String code : conflictCodes) {
            doThrow(new LiveContactService.LiveControlConflictException(code, "blocked: " + code))
                    .when(liveContactService).forceWake(402L, null);
            mockMvc.perform(post("/admin/api/contacts/402/wake")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("blocked: " + code))
                    .andExpect(jsonPath("$.code").value(code));
        }

        // Cancel turn defaults cancel_outbound_job = true when omitted or empty body
        when(liveContactService.cancelTurn(401L, true))
                .thenReturn(new LiveContactService.CancelTurnResult(401L, true, 2, true, true, null));
        mockMvc.perform(post("/admin/api/contacts/401/cancel-turn")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelled_burst").value(true))
                .andExpect(jsonPath("$.cancelled_wakes").value(2))
                .andExpect(jsonPath("$.cancelled_in_flight_turn").value(true))
                .andExpect(jsonPath("$.cancelled_outbound_job").value(true));
        verify(liveContactService).cancelTurn(401L, true);

        // Cancel turn with explicit cancel_outbound_job = false
        when(liveContactService.cancelTurn(401L, false))
                .thenReturn(new LiveContactService.CancelTurnResult(401L, false, 1, false, false, null));
        mockMvc.perform(post("/admin/api/contacts/401/cancel-turn")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cancel_outbound_job\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelled_outbound_job").value(false));
        verify(liveContactService).cancelTurn(401L, false);

        // Unknown field / non-boolean on cancel-turn -> 400
        mockMvc.perform(post("/admin/api/contacts/401/cancel-turn")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cancel_outbound_job\":\"nope\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("cancel_outbound_job must be a boolean"));

        // Evict session -> 200 OK
        when(liveContactService.evictSession(401L))
                .thenReturn(new LiveContactService.SessionEvictResult(401L, false));
        mockMvc.perform(delete("/admin/api/contacts/401/session")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(401))
                .andExpect(jsonPath("$.evicted").value(false));
    }

    @Test
    void approvesAndDiscardsShadowDraftsWithSemantic404And409Codes() throws Exception {
        // Approve without body (stored bubbles)
        when(draftResolutionService.approveDraft("draft-1", null))
                .thenReturn(new DraftResolutionService.ApproveDraftResult(
                        "draft-1", 501L, "approved", "job-10", "queued", 1, 2, List.of("hey", "later")));
        mockMvc.perform(post("/admin/api/drafts/draft-1/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.draft_id").value("draft-1"))
                .andExpect(jsonPath("$.status").value("approved"))
                .andExpect(jsonPath("$.job_id").value("job-10"))
                .andExpect(jsonPath("$.bubbles[1]").value("later"));

        // Approve with edited_bubbles
        when(draftResolutionService.approveDraft("draft-2", List.of("edited bubble")))
                .thenReturn(new DraftResolutionService.ApproveDraftResult(
                        "draft-2", 501L, "approved", "job-11", "queued", 1, 1, List.of("edited bubble")));
        mockMvc.perform(post("/admin/api/drafts/draft-2/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"edited_bubbles\":[\"edited bubble\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bubbles[0]").value("edited bubble"));

        // Approve invalid body -> 400
        mockMvc.perform(post("/admin/api/drafts/draft-2/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"edited_bubbles\":[123]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("edited_bubbles must be an array of strings"));

        mockMvc.perform(post("/admin/api/drafts/draft-2/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"extra\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Unexpected request property 'extra'"));

        // Approve missing draft -> 404 draft_not_found
        when(draftResolutionService.approveDraft("missing", null))
                .thenThrow(new DraftResolutionService.DraftNotFoundException("Shadow draft not found: missing"));
        mockMvc.perform(post("/admin/api/drafts/missing/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("Shadow draft not found: missing"))
                .andExpect(jsonPath("$.code").value("draft_not_found"));

        // Approve already resolved draft -> 409 draft_already_resolved
        when(draftResolutionService.approveDraft("draft-1", null))
                .thenThrow(new DraftResolutionService.DraftAlreadyResolvedException(
                        "Shadow draft draft-1 is already approved"));
        mockMvc.perform(post("/admin/api/drafts/draft-1/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("Shadow draft draft-1 is already approved"))
                .andExpect(jsonPath("$.code").value("draft_already_resolved"));

        // Non-draft IllegalStateException (e.g. human_takeover_active) stays 503 without draft_already_resolved
        when(draftResolutionService.approveDraft("draft-3", null))
                .thenThrow(new IllegalStateException("human_takeover_active"));
        mockMvc.perform(post("/admin/api/drafts/draft-3/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("human_takeover_active"))
                .andExpect(jsonPath("$.code").doesNotExist());

        // Discard success -> 200
        when(draftResolutionService.discardDraft("draft-4"))
                .thenReturn(new DraftResolutionService.DiscardDraftResult("draft-4", 501L, "discarded"));
        mockMvc.perform(delete("/admin/api/drafts/draft-4")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.draft_id").value("draft-4"))
                .andExpect(jsonPath("$.status").value("discarded"));

        // Discard missing -> 404 draft_not_found
        when(draftResolutionService.discardDraft("missing"))
                .thenThrow(new DraftResolutionService.DraftNotFoundException("Shadow draft not found: missing"));
        mockMvc.perform(delete("/admin/api/drafts/missing")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("draft_not_found"));

        // Discard already resolved -> 409 draft_already_resolved
        when(draftResolutionService.discardDraft("draft-4"))
                .thenThrow(new DraftResolutionService.DraftAlreadyResolvedException(
                        "Shadow draft draft-4 is already discarded"));
        mockMvc.perform(delete("/admin/api/drafts/draft-4")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("draft_already_resolved"));
    }

    @Test
    void streamsLiveSnapshotMessagesHintAndHeartbeatViaCookieAuthAndPassesAsyncDispatch()
            throws Exception {
        // Unauthenticated and query-string-token requests are rejected (401); never query-string tokens.
        mockMvc.perform(get("/admin/api/contacts/201/live/stream")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/admin/api/contacts/201/live/stream").param("token", ADMIN_TOKEN))
                .andExpect(status().isUnauthorized());

        MvcResult login = mockMvc.perform(post("/admin/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookie = login.getResponse().getCookie(AdminSessionSigner.COOKIE_NAME);
        assertThat(cookie).isNotNull();

        // Invalid chat_id -> 400
        mockMvc.perform(get("/admin/api/contacts/0/live/stream").cookie(cookie))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("chat_id must be a positive integer"));

        LiveContactService.ConnectorLiveState initialConnector = new LiveContactService.ConnectorLiveState(
                true, null, "Alice", "alice_tg", "online", 1796558300L, false, 0,
                true, 1796558350L, false, 1796550000L, null, null,
                false, "viewport_hold", 30.0);
        LiveContactService.ContactLiveSnapshot initial =
                sampleLiveSnapshot(201L, "in_chat_hold", initialConnector);

        LiveContactService.ConnectorLiveState updatedConnector = new LiveContactService.ConnectorLiveState(
                true, null, "Alice", "alice_tg", "online", 1796558300L, true, 1,
                true, 1796558355L, false, 1796550000L, null, null,
                true, "typing", null);
        LiveContactService.ContactLiveSnapshot updated =
                sampleLiveSnapshot(201L, "active_turn", updatedConnector);

        when(liveContactService.getContactLive(201L)).thenReturn(initial);
        when(liveContactService.getContactLiveSnapshotCached(201L)).thenReturn(updated);

        MvcResult asyncResult = mockMvc.perform(get("/admin/api/contacts/201/live/stream").cookie(cookie))
                .andExpect(request().asyncStarted())
                .andExpect(header().string("X-Accel-Buffering", "no"))
                .andExpect(header().string("Cache-Control", "no-cache, no-store"))
                .andReturn();

        assertThat(liveMonitorSseHub.subscriberCount(201L)).isEqualTo(1);

        // Publish coalesced events + explicit heartbeat, then complete so MockMvc asyncDispatch finishes.
        liveMonitorEventBus.publishMessagesHint(201L, 905L);
        liveMonitorEventBus.publishMessagesHint(201L, 906L);
        liveMonitorEventBus.publishSnapshotChanged(201L);
        liveMonitorEventBus.publishSnapshotChanged(201L);
        Thread.sleep(220);
        liveMonitorSseHub.emitHeartbeatNow();
        liveMonitorSseHub.completeAll();

        MvcResult completed = mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn();

        String body = completed.getResponse().getContentAsString();
        assertThat(completed.getResponse().getContentType()).startsWith("text/event-stream");
        assertThat(body)
                .contains("event:live_snapshot")
                .contains("\"motor_phase\":\"viewport_hold\"")
                .contains("\"motor_phase\":\"typing\"")
                .contains("\"daemon_typing\":true")
                .contains("event:messages_hint")
                .contains("\"latest_msg_id\":906")
                .doesNotContain("\"latest_msg_id\":905")
                .contains("event:heartbeat")
                .contains("\"timestamp\":\"2026-12-06T12:00:00Z\"");
        assertThat(liveMonitorSseHub.subscriberCount(201L)).isZero();
    }

    @Test
    void handlesComposeHoldAndSendHumanEndpointsWithAuthCsrfAndValidation() throws Exception {
        // Unauthenticated -> 401
        mockMvc.perform(post("/admin/api/contacts/201/compose-hold")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":true}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/admin/api/contacts/201/send-human")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"hello\"}"))
                .andExpect(status().isUnauthorized());

        MvcResult login = mockMvc.perform(post("/admin/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookie = login.getResponse().getCookie(AdminSessionSigner.COOKIE_NAME);
        assertThat(cookie).isNotNull();

        // Cookie auth without CSRF -> 403
        mockMvc.perform(post("/admin/api/contacts/201/compose-hold")
                        .cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/admin/api/contacts/201/send-human")
                        .cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"hello\"}"))
                .andExpect(status().isForbidden());

        // Validation errors -> 400
        mockMvc.perform(post("/admin/api/contacts/201/compose-hold")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":\"yes\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/admin/api/contacts/201/send-human")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"   \"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/admin/api/contacts/201/send-human")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"hi\",\"reply_to_msg_id\":0}"))
                .andExpect(status().isBadRequest());

        // Valid compose-hold -> 200
        when(liveContactService.setComposeHold(201L, true))
                .thenReturn(new LiveContactService.ComposeHoldResult(201L, true, NOW.plusSeconds(30), 30L, true));
        mockMvc.perform(post("/admin/api/contacts/201/compose-hold")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chat_id").value(201))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.ttl_sec").value(30))
                .andExpect(jsonPath("$.cancelled_in_flight_turn").value(true));

        // Force Wake while composing hold active -> 409 composing_hold_active
        doThrow(new LiveContactService.LiveControlConflictException(
                        LiveContactService.CODE_COMPOSING_HOLD_ACTIVE,
                        "Cannot wake chat_id=201: a Dashboard composing hold is active"))
                .when(liveContactService)
                .forceWake(201L, null);
        mockMvc.perform(post("/admin/api/contacts/201/wake")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("composing_hold_active"));

        // Valid send-human -> 200
        when(liveContactService.sendHumanMessage(201L, "Jumping in!", 42L, false))
                .thenReturn(new LiveContactService.SendHumanMessageResult(
                        201L, 99L, 1795975950L, "human", 1, true, 1, true));
        mockMvc.perform(post("/admin/api/contacts/201/send-human")
                        .cookie(cookie)
                        .header(EnvoyAdminAuthFilter.CSRF_HEADER_NAME, EnvoyAdminAuthFilter.CSRF_HEADER_VALUE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Jumping in!\",\"reply_to_msg_id\":42,\"mark_read\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.msg_id").value(99))
                .andExpect(jsonPath("$.origin").value("human"))
                .andExpect(jsonPath("$.cancelled_jobs").value(1))
                .andExpect(jsonPath("$.auto_unpaused").value(true));
        verify(liveContactService).sendHumanMessage(201L, "Jumping in!", 42L, false);
    }

    private static LiveContactService.ContactLiveSnapshot sampleLiveSnapshot(
            long chatId, String state, LiveContactService.ConnectorLiveState connector) {
        return new LiveContactService.ContactLiveSnapshot(
                chatId,
                NOW,
                true,
                List.of("friend"),
                "friend",
                "autonomous",
                null,
                null,
                false,
                null,
                null,
                0.55,
                state,
                false,
                0,
                null,
                new FocusPacingEngine.FocusSnapshot(0.65, 2.0, 15.0, 18.0),
                null,
                List.of(),
                new LiveContactService.WarmSessionSummary(
                        "sess-" + chatId, NOW.minusSeconds(60), NOW.plusSeconds(300), 2, 1000, 1400, 50L, false),
                List.of(),
                List.of(),
                List.of(new LiveContactService.TurnDecisionSummary(
                        1L, "sess-" + chatId, "friend", "kimi-k3", "5m", "send_message",
                        200, 30, 0, 150, 0, 1, 0.002, 0.2, 450L, 0.65, 18.0, "normal", 0.55, false, NOW)),
                List.of(new ChatActivityTracker.TurnEvent(
                        ChatActivityTracker.TurnEventKind.INTERRUPTION,
                        "peer_preempted",
                        "Preempted by newer peer message",
                        NOW.minusSeconds(5))),
                true,
                null,
                null,
                null,
                null,
                "Preempted by newer peer message",
                NOW.minusSeconds(5),
                connector);
    }
}
