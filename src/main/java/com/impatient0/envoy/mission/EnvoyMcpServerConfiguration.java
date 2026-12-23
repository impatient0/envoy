package com.impatient0.envoy.mission;

import com.impatient0.envoy.mcp.DialogMcpClientFactory;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.MissionRepository;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.DispatcherType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring wiring for Envoy's mission engine, draft resolution, status metrics, deadline sweeper,
 * and Bearer-authenticated stateless Streamable HTTP {@code /mcp} server (ADR 0002 §3, ADR 0004 §5).
 */
@Configuration
@EnableConfigurationProperties(EnvoyMcpServerProperties.class)
public class EnvoyMcpServerConfiguration {

    // Owner Control Protocol v3.0 §4 / ADR 0022 §1: Keep the 3-actor ontology (owner vs. driving agent vs. Envoy) explicit with v3.0 tool names.
    static final String ENVOY_MCP_SERVER_INSTRUCTIONS =
            "Envoy is an autonomous per-dialog Telegram DM proxy acting on behalf of the human owner. "
                    + "Keep the three actors distinct: the human owner, the driving agent (you, the MCP/webhook control plane), "
                    + "and Envoy (the separate DM proxy replying in the owner's voice). "
                    + "Questions from Telegram contacts are addressed to the human owner, never to the driving agent or Envoy; "
                    + "escalations, shadow drafts, and mission updates report actions taken by Envoy. "
                    + "The driving agent does not send Telegram messages or author shadow drafts directly: "
                    + "use resolve_draft only for Envoy-created pending shadow drafts, "
                    + "start_mission/continue_mission/cancel_mission to instruct Envoy to message or monitor contacts, "
                    + "and update_contact_settings/set_chat_pause to manage per-chat autonomy.";

    @Bean
    @ConditionalOnMissingBean(EffectiveModeResolver.class)
    public EffectiveModeResolver effectiveModeResolver(
            DirectiveRepository directiveRepository,
            Clock clock,
            @Value("${envoy.missions.temporary-autonomy-tail-watch:30m}") Duration tailWatchWindow) {
        return new EffectiveModeResolver(directiveRepository, clock, tailWatchWindow);
    }

    @Bean
    @ConditionalOnMissingBean(MissionService.class)
    public MissionService missionService(
            MissionRepository missionRepository,
            DirectiveRepository directiveRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            PolicyResolver policyResolver,
            MacroAvailabilityPlanner availabilityPlanner,
            ScheduledWakeService wakeService,
            HermesWebhookClient hermesWebhookClient,
            ContactSettingsService contactSettingsService,
            JsonMapper jsonMapper,
            Clock clock) {
        return new MissionService(
                missionRepository,
                directiveRepository,
                tgCadenceReadOnly,
                policyResolver,
                availabilityPlanner,
                wakeService,
                hermesWebhookClient,
                contactSettingsService,
                jsonMapper,
                clock);
    }

    @Bean
    @ConditionalOnMissingBean(DraftResolutionService.class)
    public DraftResolutionService draftResolutionService(
            ShadowDraftRepository shadowDraftRepository,
            TgCadenceControlClient controlClient,
            DialogMcpClientFactory dialogClientFactory,
            TgCadenceMcpProperties mcpProperties,
            @Value("${envoy.scheduler.token-ttl-sec:900}") int tokenTtlSec,
            LiveMonitorEventBus liveMonitorEventBus,
            JsonMapper jsonMapper,
            Clock clock) {
        return new DraftResolutionService(
                shadowDraftRepository,
                Objects.requireNonNull(controlClient, "controlClient must not be null")::mintDialogToken,
                dialogClientFactory::open,
                Objects.requireNonNull(mcpProperties, "mcpProperties must not be null").baseUrl(),
                tokenTtlSec,
                liveMonitorEventBus,
                jsonMapper,
                clock);
    }

    @Bean
    @ConditionalOnMissingBean(EnvoyStatusService.class)
    public EnvoyStatusService envoyStatusService(
            CacheSessionStore sessionStore,
            DialogActorCoordinator coordinator,
            ScheduledWakeRepository wakeRepository,
            ShadowDraftRepository shadowDraftRepository,
            MissionRepository missionRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            Clock clock) {
        return new EnvoyStatusService(
                sessionStore,
                coordinator,
                wakeRepository,
                shadowDraftRepository,
                missionRepository,
                turnTelemetryRepository,
                clock);
    }

    @Bean
    @ConditionalOnMissingBean(ContactControlService.class)
    public ContactControlService contactControlService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            PolicyOverrideService policyOverrideService,
            EffectiveModeResolver effectiveModeResolver,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            ObjectProvider<IncomingBurstSettler> burstSettlerProvider,
            ObjectProvider<ScheduledWakeService> wakeServiceProvider,
            ObjectProvider<DialogActorCoordinator> coordinatorProvider,
            TgCadenceControlClient controlClient,
            MediaArtifactRepository mediaArtifactRepository,
            Clock clock) {
        // Resolve settler, wake service, & coordinator lazily at pause time to avoid Spring constructor cycles (ADR 0006 §5, ADR 0009 §3).
        return new ContactControlService(
                contactSettingsService,
                policyResolver,
                policyOverrideService,
                effectiveModeResolver,
                tgCadenceReadOnly,
                chatId -> {
                    burstSettlerProvider.getObject().cancelPendingBurst(chatId);
                    wakeServiceProvider.getObject().cancelAllPendingWakes(chatId);
                },
                chatId -> coordinatorProvider.getObject().cancelChat(chatId),
                controlClient,
                mediaArtifactRepository,
                clock);
    }

    @Bean
    public HttpServletStatelessServerTransport envoyMcpTransport(
            EnvoyMcpServerProperties properties, JsonMapper jsonMapper) {
        McpJsonMapper mcpMapper = new JacksonMcpJsonMapper(jsonMapper);
        return HttpServletStatelessServerTransport.builder()
                .jsonMapper(mcpMapper)
                .messageEndpoint(properties.endpoint())
                .build();
    }

    @Bean
    public ServletRegistrationBean<HttpServletStatelessServerTransport> envoyMcpServletRegistration(
            HttpServletStatelessServerTransport transport, EnvoyMcpServerProperties properties) {
        ServletRegistrationBean<HttpServletStatelessServerTransport> reg =
                new ServletRegistrationBean<>(transport, properties.endpoint());
        reg.setName("envoyMcpServlet");
        reg.setLoadOnStartup(1);
        return reg;
    }

    @Bean
    public FilterRegistrationBean<EnvoyMcpBearerAuthFilter> envoyMcpBearerAuthFilterRegistration(
            EnvoyMcpServerProperties properties) {
        FilterRegistrationBean<EnvoyMcpBearerAuthFilter> reg =
                new FilterRegistrationBean<>(new EnvoyMcpBearerAuthFilter(properties));
        reg.setName("envoyMcpBearerAuthFilter");
        // ADR 0002 / ADR 0003 §2: Fail-closed Bearer auth for /mcp and /actuator/metrics*;
        // /actuator/health and /actuator/info stay unauthenticated for container probes.
        reg.addUrlPatterns(
                properties.endpoint(),
                properties.endpoint() + "/*",
                "/actuator/metrics",
                "/actuator/metrics/*");
        reg.setDispatcherTypes(EnumSet.of(DispatcherType.REQUEST));
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return reg;
    }

    @Bean(destroyMethod = "close")
    public McpStatelessSyncServer envoyMcpServer(
            HttpServletStatelessServerTransport transport,
            ContactControlService contactControlService,
            MissionService missionService,
            DraftResolutionService draftResolutionService,
            EnvoyStatusService envoyStatusService,
            JsonMapper jsonMapper) {
        McpJsonMapper mcpMapper = new JacksonMcpJsonMapper(jsonMapper);
        List<McpStatelessServerFeatures.SyncToolSpecification> specs = List.of(
                // Owner Control Protocol v3.0 §4 / ADR 0022 §1: Consolidated 9-tool contact, draft, mission, & status surface.
                buildTool(
                        "list_contacts",
                        "List Envoy-configured contacts (optionally merging unconfigured visible tg-cadence dialogs), or perform exact batch pre-flight eligibility lookup for specific chat_ids, including effective_mode, temporary_autonomy_active, and temporary_autonomy_eligible.",
                        schema(
                                orderedMap(
                                        "chat_ids", orderedMap(
                                                "type", List.of("array", "null"),
                                                "items", Map.of("type", "integer"),
                                                "description", "Optional non-empty array of positive Telegram chat_ids for exact batch pre-flight lookup via tg-cadence (mutually exclusive with tags, mode, paused_only=true, include_unconfigured=true)."),
                                        "tags", orderedMap(
                                                "type", List.of("array", "null"),
                                                "items", Map.of("type", "string"),
                                                "description", "Filter contacts containing all specified tags."),
                                        "mode", orderedMap(
                                                "type", List.of("string", "null"),
                                                "description", "Filter by resolved policy_mode: ignore | observe_only | shadow_draft | autonomous."),
                                        "paused_only", orderedMap(
                                                "type", List.of("boolean", "null"),
                                                "description", "When true, return only contacts with autonomy_paused=true (default false)."),
                                        "include_unconfigured", orderedMap(
                                                "type", List.of("boolean", "null"),
                                                "description", "When true, fetch visible dialogs from tg-cadence /mcp/ro get_inbox_status, enrich metadata, reconcile last_human_message_at, and include unconfigured chats (default false).")),
                                List.of()),
                        annotations("List Contacts", true, false, true),
                        args -> Map.of("contacts", contactControlService.listContactsForMcp(
                                extractOptionalPositiveLongList(args.get("chat_ids"), "chat_ids"),
                                extractStrictStringList(args.get("tags"), "tags"),
                                asString(args.get("mode")),
                                Boolean.TRUE.equals(asBoolean(args.get("paused_only"))),
                                Boolean.TRUE.equals(asBoolean(args.get("include_unconfigured"))))),
                        jsonMapper),
                buildTool(
                        "update_contact_settings",
                        "Update Envoy-owned per-chat contact settings in chat_settings and bounded low-blast-radius policy overrides (mode, availability_windows, allow_emergency_quiet_hours_bypass, instructions).",
                        schema(
                                orderedMap(
                                        "chat_id", orderedMap(
                                                "type", "integer",
                                                "description", "Positive Telegram chat_id."),
                                        "tags", orderedMap(
                                                "type", List.of("array", "null"),
                                                "items", Map.of("type", "string"),
                                                "description", "Replace tags when non-null (pass [] to clear)."),
                                        "mode_override", orderedMap(
                                                "type", List.of("string", "null"),
                                                "description", "Explicit mode override: ignore | observe_only | shadow_draft | autonomous."),
                                        "clear_mode_override", orderedMap(
                                                "type", List.of("boolean", "null"),
                                                "description", "Clear mode_override when true (mutually exclusive with mode_override)."),
                                        "external_peer_id", orderedMap(
                                                "type", List.of("string", "null"),
                                                "description", "Optional Honcho external peer identifier."),
                                        "clear_external_peer_id", orderedMap(
                                                "type", List.of("boolean", "null"),
                                                "description", "Clear external_peer_id when true (mutually exclusive with external_peer_id)."),
                                        "availability_windows", orderedMap(
                                                "type", List.of("array", "null"),
                                                "items", Map.of("type", "string"),
                                                "description", "Optional per-chat availability windows in HH:MM-HH:MM format (replaces chat-level override)."),
                                        "allow_emergency_quiet_hours_bypass", orderedMap(
                                                "type", List.of("boolean", "null"),
                                                "description", "Optional per-chat emergency quiet-hours bypass flag override."),
                                        "instructions", orderedMap(
                                                "type", List.of("array", "null"),
                                                "items", Map.of("type", "string"),
                                                "description", "Optional chat-level instructions override (replaces chat-level SQLite override)."),
                                        "clear_policy_fields", orderedMap(
                                                "type", List.of("array", "null"),
                                                "items", orderedMap(
                                                        "type", "string",
                                                        "enum", List.of(
                                                                "availability_windows",
                                                                "allow_emergency_quiet_hours_bypass",
                                                                "instructions")),
                                                "description", "Clear chat-level SQLite overrides for the specified fields (mutually exclusive with setting the same field).")),
                                List.of("chat_id")),
                        annotations("Update Contact Settings", false, false, true),
                        args -> contactControlService.updateContactSettings(
                                requirePositiveLong(args.get("chat_id"), "chat_id"),
                                extractStrictStringList(args.get("tags"), "tags"),
                                asString(args.get("mode_override")),
                                Boolean.TRUE.equals(asBoolean(args.get("clear_mode_override"))),
                                asString(args.get("external_peer_id")),
                                Boolean.TRUE.equals(asBoolean(args.get("clear_external_peer_id"))),
                                extractStrictStringList(args.get("availability_windows"), "availability_windows"),
                                asStrictBoolean(args.get("allow_emergency_quiet_hours_bypass"), "allow_emergency_quiet_hours_bypass"),
                                extractStrictStringList(args.get("instructions"), "instructions"),
                                extractStrictStringList(args.get("clear_policy_fields"), "clear_policy_fields")),
                        jsonMapper),
                buildTool(
                        "set_chat_pause",
                        "Pause or resume Envoy autonomy for a chat_id; pausing cancels pending Envoy burst-settling and wakes, interrupts any in-flight turn, and calls tg-cadence cancel_outbound_jobs.",
                        schema(
                                orderedMap(
                                        "chat_id", orderedMap(
                                                "type", "integer",
                                                "description", "Positive Telegram chat_id."),
                                        "paused", orderedMap(
                                                "type", "boolean",
                                                "description", "True to pause Envoy autonomy; false to clear the pause latch (idempotent)."),
                                        "reason", orderedMap(
                                                "type", List.of("string", "null"),
                                                "description", "Required non-blank pause reason when paused=true; must be omitted or blank when paused=false.")),
                                List.of("chat_id", "paused")),
                        annotations("Set Chat Pause", false, false, true),
                        args -> contactControlService.setChatPause(
                                requirePositiveLong(args.get("chat_id"), "chat_id"),
                                requireBoolean(args.get("paused"), "paused"),
                                asString(args.get("reason"))),
                        jsonMapper),
                buildTool(
                        "start_mission",
                        "Start a single- or multi-contact mission (proactive outreach or passive standing instruction) with all-or-nothing pre-flight eligibility checks, required definition_of_done, execution_mode gating, optional one_shot fire-and-forget mode, and completion policy.",
                        schema(
                                orderedMap(
                                        "targets", Map.of(
                                                "type", "array",
                                                "items", Map.of("oneOf", List.of(
                                                        Map.of("type", "integer"),
                                                        schema(
                                                                orderedMap(
                                                                        "chat_id", Map.of("type", "integer"),
                                                                        "objective", Map.of("type", List.of("string", "null")),
                                                                        "definition_of_done", Map.of("type", List.of("string", "null")),
                                                                        "one_shot", Map.of("type", List.of("boolean", "null")),
                                                                        "execution_mode", Map.of("type", List.of("string", "null"), "description", "Optional per-target override: default | allow_shadow_drafts | temporary_autonomy.")),
                                                                List.of("chat_id")))),
                                                "description", "Target chat_ids or {chat_id, objective?, definition_of_done?, one_shot?, execution_mode?} override objects."),
                                        "objective", Map.of("type", "string", "description", "Shared mission objective."),
                                        "definition_of_done", Map.of("type", "string", "description", "Required non-blank condition before Envoy may resolve a target directive (still overridable per target with a non-blank value)."),
                                        "one_shot", Map.of("type", List.of("boolean", "null"), "description", "Set true for fire-and-forget announcements or verbatim sends requiring no peer confirmation (Envoy confirms only when the turn explicitly records outcome='confirmed' alongside a committed outbound write or save_shadow_draft); leave false (default) for reply-awaiting outreach requiring post-directive peer evidence."),
                                        "proactive", Map.of("type", List.of("boolean", "null"), "description", "When true (default), schedules staggered proactive wakes immediately; when false, creates mission and directive rows without scheduling proactive wakes."),
                                        "execution_mode", Map.of("type", List.of("string", "null"), "description", "default (default: requires autonomous when proactive=true, or autonomous/shadow_draft when proactive=false) | allow_shadow_drafts (permits autonomous and shadow_draft) | temporary_autonomy (permits autonomous, shadow_draft, and observe_only with a runnable model and send_message tool; requires strictly future deadline_at). Overridable per target."),
                                        "completion_mode", Map.of("type", List.of("string", "null"), "description", "collect_all | require_all_confirmed | quorum_confirmed | first_confirmed."),
                                        "quorum_count", Map.of("type", List.of("integer", "null"), "description", "Required confirmations when completion_mode is quorum_confirmed."),
                                        "urgency", Map.of("type", List.of("string", "null"), "description", "normal (default, clamps to availability_windows/quiet hours) | urgent (short delay, clamps to availability_windows/quiet hours) | immediate (bypasses quiet hours; use only when owner explicitly wants to message right now during quiet hours)."),
                                        "notify_on_progress", Map.of("type", List.of("boolean", "null"), "description", "Emit directive_resolved webhooks as each contact answers."),
                                        "context_notes", Map.of("type", List.of("string", "null"), "description", "Optional extra context for the mission."),
                                        "deadline_at", Map.of("type", List.of("string", "null"), "description", "Optional ISO-8601 UTC deadline timestamp; required and strictly in the future whenever any target has effective execution_mode='temporary_autonomy'.")),
                                List.of("targets", "objective", "definition_of_done")),
                        annotations("Start Mission", false, false, false),
                        args -> missionService.startMission(parseStartMissionRequest(args)),
                        jsonMapper),
                buildTool(
                        "continue_mission",
                        "Issue round-2 follow-up instructions for specific contacts under an existing mission and schedule staggered wakes. Never silently inherits temporary_autonomy from superseded directives.",
                        schema(
                                orderedMap(
                                        "mission_id", Map.of("type", "string"),
                                        "updates", Map.of(
                                                "type", "array",
                                                "items", schema(
                                                        orderedMap(
                                                                "chat_id", Map.of("type", "integer"),
                                                                "instruction", Map.of("type", List.of("string", "null")),
                                                                "objective", Map.of("type", List.of("string", "null")),
                                                                "definition_of_done", Map.of("type", List.of("string", "null"), "description", "Optional override; inherits parent mission definition_of_done when omitted."),
                                                                "one_shot", Map.of("type", List.of("boolean", "null"), "description", "Set true for fire-and-forget sends requiring no peer confirmation; defaults to false."),
                                                                "execution_mode", Map.of("type", List.of("string", "null"), "description", "Optional per-update override: default | allow_shadow_drafts | temporary_autonomy.")),
                                                        List.of("chat_id"))),
                                        "deadline_at", Map.of("type", List.of("string", "null"), "description", "Optional ISO-8601 UTC deadline timestamp; effective deadline must be strictly in the future when any update uses temporary_autonomy."),
                                        "urgency", Map.of("type", List.of("string", "null"), "description", "normal | urgent (both clamp to availability_windows/quiet hours) | immediate (bypasses quiet hours; use only when owner explicitly wants to message right now during quiet hours). Defaults to existing mission urgency."),
                                        "execution_mode", Map.of("type", List.of("string", "null"), "description", "default (default) | allow_shadow_drafts | temporary_autonomy. Never silently inherits temporary_autonomy from superseded directives.")),
                                List.of("mission_id", "updates")),
                        annotations("Continue Mission", false, false, false),
                        args -> missionService.continueMission(
                                asString(args.get("mission_id")),
                                parseContinuationUpdates(args.get("updates")),
                                parseOptionalInstant(args.get("deadline_at"), "deadline_at"),
                                asString(args.get("urgency")),
                                asString(args.get("execution_mode"))),
                        jsonMapper),
                buildTool(
                        "cancel_mission",
                        "Cancel an active mission (or only one target chat_id under it, re-evaluating the parent mission), cancel pending proactive wakes, and emit mission_completed if finalized. Idempotent on already non-active missions.",
                        schema(
                                orderedMap(
                                        "mission_id", Map.of("type", "string"),
                                        "chat_id", Map.of("type", List.of("integer", "null"), "description", "Optional positive Telegram chat_id to cancel only that target's active directive(s) under mission_id; omit to cancel the entire mission."),
                                        "reason", Map.of("type", List.of("string", "null"))),
                                List.of("mission_id")),
                        annotations("Cancel Mission", false, true, true),
                        args -> missionService.cancelMission(
                                asString(args.get("mission_id")),
                                asOptionalPositiveLong(args.get("chat_id"), "chat_id"),
                                asString(args.get("reason"))),
                        jsonMapper),
                buildTool(
                        "get_missions",
                        "Fetch Envoy missions in a uniform {\"missions\": [MissionDetails, ...]} envelope, either for a single mission_id or all missions optionally filtered by status.",
                        schema(
                                orderedMap(
                                        "mission_id", orderedMap(
                                                "type", List.of("string", "null"),
                                                "description", "Optional mission_id to fetch (mutually exclusive with status)."),
                                        "status", orderedMap(
                                                "type", List.of("string", "null"),
                                                "description", "Optional status filter: active | completed | failed | deadline_exceeded | cancelled (mutually exclusive with mission_id).")),
                                List.of()),
                        annotations("Get Missions", true, false, true),
                        args -> Map.of("missions", missionService.getMissions(
                                asString(args.get("mission_id")),
                                asString(args.get("status")))),
                        jsonMapper),
                buildTool(
                        "resolve_draft",
                        "Approve (optionally replacing bubbles) or discard a pending shadow draft.",
                        schema(
                                orderedMap(
                                        "draft_id", orderedMap(
                                                "type", "string",
                                                "description", "Pending shadow draft identifier."),
                                        "decision", orderedMap(
                                                "type", "string",
                                                "enum", List.of("approve", "discard"),
                                                "description", "Resolution decision: approve | discard."),
                                        "edited_bubbles", orderedMap(
                                                "type", List.of("array", "null"),
                                                "items", Map.of("type", "string"),
                                                "description", "Optional replacement bubbles when decision='approve'; must be omitted or null when decision='discard'.")),
                                List.of("draft_id", "decision")),
                        annotations("Resolve Shadow Draft", false, false, false),
                        args -> resolveDraft(
                                draftResolutionService,
                                asString(args.get("draft_id")),
                                asString(args.get("decision")),
                                args.get("edited_bubbles")),
                        jsonMapper),
                buildTool(
                        "get_envoy_status",
                        "Return active CacheSession/actor counts, pending wakes/drafts/missions, and 24h token/cache-hit/cost telemetry.",
                        schema(Map.of(), List.of()),
                        annotations("Get Envoy Status", true, false, true),
                        args -> envoyStatusService.getEnvoyStatus(),
                        jsonMapper));

        return McpServer.sync(transport)
                .serverInfo("envoy", "0.1.0")
                .instructions(ENVOY_MCP_SERVER_INSTRUCTIONS)
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .jsonMapper(mcpMapper)
                .tools(specs)
                .build();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(
            prefix = "envoy.missions",
            name = "deadline-sweep-enabled",
            havingValue = "true",
            matchIfMissing = true)
    static class MissionDeadlineSweepConfiguration {

        @Bean
        public MissionDeadlineSweeper missionDeadlineSweeper(MissionService missionService) {
            return new MissionDeadlineSweeper(missionService);
        }
    }

    public static class MissionDeadlineSweeper {
        private final MissionService missionService;

        public MissionDeadlineSweeper(MissionService missionService) {
            this.missionService = Objects.requireNonNull(missionService, "missionService must not be null");
        }

        @Scheduled(fixedDelayString = "${envoy.missions.deadline-sweep-interval:15s}")
        public void sweepExpiredMissions() {
            missionService.sweepExpiredMissions();
        }
    }

    private static McpStatelessServerFeatures.SyncToolSpecification buildTool(
            String name,
            String description,
            Map<String, Object> inputSchema,
            McpSchema.ToolAnnotations annotations,
            Function<Map<String, Object>, Object> handler,
            JsonMapper jsonMapper) {
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name(name)
                .description(description)
                .inputSchema(inputSchema)
                .annotations(annotations)
                .build();
        return McpStatelessServerFeatures.SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((ctx, req) -> {
                    Map<String, Object> args = req.arguments() == null ? Map.of() : req.arguments();
                    try {
                        Object result = handler.apply(args);
                        return successResult(jsonMapper, result);
                    } catch (MissionService.MissionEligibilityException ex) {
                        return errorResult(jsonMapper, Map.of(
                                "error", ex.getMessage(),
                                "ineligible_targets", ex.ineligibleTargets()));
                    } catch (RuntimeException ex) {
                        String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                        return errorResult(jsonMapper, Map.of("error", msg));
                    }
                })
                .build();
    }

    private static McpSchema.CallToolResult successResult(JsonMapper jsonMapper, Object payload) {
        try {
            String json = jsonMapper.writeValueAsString(payload);
            Map<?, ?> structured = jsonMapper.readValue(json, Map.class);
            return McpSchema.CallToolResult.builder()
                    .addTextContent(json)
                    .structuredContent(structured)
                    .isError(false)
                    .build();
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize MCP tool response", ex);
        }
    }

    private static McpSchema.CallToolResult errorResult(JsonMapper jsonMapper, Object payload) {
        try {
            String json = jsonMapper.writeValueAsString(payload);
            return McpSchema.CallToolResult.builder()
                    .addTextContent(json)
                    .isError(true)
                    .build();
        } catch (JacksonException ex) {
            return McpSchema.CallToolResult.builder()
                    .addTextContent("{\"error\":\"Failed to serialize error\"}")
                    .isError(true)
                    .build();
        }
    }

    private static McpSchema.ToolAnnotations annotations(
            String title, boolean readOnly, boolean destructive, boolean idempotent) {
        return McpSchema.ToolAnnotations.builder()
                .title(title)
                .readOnlyHint(readOnly)
                .destructiveHint(destructive)
                .idempotentHint(idempotent)
                .openWorldHint(false)
                .build();
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", properties);
        if (required != null && !required.isEmpty()) {
            s.put("required", required);
        }
        s.put("additionalProperties", false);
        return s;
    }

    private static Map<String, Object> orderedMap(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static MissionService.StartMissionRequest parseStartMissionRequest(Map<String, Object> args) {
        List<MissionService.MissionTarget> targets = parseMissionTargets(args.get("targets"));
        Boolean oneShot = asStrictBoolean(args.get("one_shot"), "one_shot");
        Boolean proactive = asStrictBoolean(args.get("proactive"), "proactive");
        Boolean notifyOnProgress = asStrictBoolean(args.get("notify_on_progress"), "notify_on_progress");
        return new MissionService.StartMissionRequest(
                targets,
                asString(args.get("objective")),
                asString(args.get("definition_of_done")),
                Boolean.TRUE.equals(oneShot),
                proactive == null || proactive,
                asString(args.get("execution_mode")),
                asString(args.get("completion_mode")),
                asInteger(args.get("quorum_count")),
                asString(args.get("urgency")),
                Boolean.TRUE.equals(notifyOnProgress),
                asString(args.get("context_notes")),
                parseOptionalInstant(args.get("deadline_at"), "deadline_at"));
    }

    private static List<MissionService.MissionTarget> parseMissionTargets(Object raw) {
        if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
            throw new IllegalArgumentException("targets must be a non-empty array");
        }
        List<MissionService.MissionTarget> targets = new ArrayList<>(col.size());
        for (Object item : col) {
            if (item instanceof Number) {
                long chatId = requirePositiveLong(item, "targets[]");
                targets.add(new MissionService.MissionTarget(chatId, null, null, null, null));
            } else if (item instanceof Map<?, ?> map) {
                long chatId = requirePositiveLong(map.get("chat_id"), "targets[].chat_id");
                String obj = asString(map.get("objective"));
                String dod = asString(map.get("definition_of_done"));
                Boolean oneShot = asStrictBoolean(map.get("one_shot"), "targets[].one_shot");
                String executionMode = asString(map.get("execution_mode"));
                targets.add(new MissionService.MissionTarget(chatId, obj, dod, oneShot, executionMode));
            } else {
                throw new IllegalArgumentException("Each target must be a numeric chat_id or an object with chat_id");
            }
        }
        return targets;
    }

    private static List<MissionService.ContinuationUpdate> parseContinuationUpdates(Object raw) {
        if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
            throw new IllegalArgumentException("updates must be a non-empty array");
        }
        List<MissionService.ContinuationUpdate> updates = new ArrayList<>(col.size());
        for (Object item : col) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("Each update must be an object with chat_id");
            }
            long chatId = requirePositiveLong(map.get("chat_id"), "updates[].chat_id");
            String instruction = asString(map.get("instruction"));
            if (instruction == null || instruction.isBlank()) {
                instruction = asString(map.get("objective"));
            }
            String dod = asString(map.get("definition_of_done"));
            Boolean oneShot = asStrictBoolean(map.get("one_shot"), "updates[].one_shot");
            String executionMode = asString(map.get("execution_mode"));
            updates.add(new MissionService.ContinuationUpdate(chatId, instruction, dod, oneShot, executionMode));
        }
        return updates;
    }

    private static Long asOptionalPositiveLong(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        return requirePositiveLong(raw, field);
    }

    // ADR 0018 §1: Consolidated resolve_draft(draft_id, decision, edited_bubbles?) for Owner Control Protocol v2.0.
    private static Object resolveDraft(
            DraftResolutionService draftResolutionService,
            String draftId,
            String decision,
            Object rawEditedBubbles) {
        if (decision == null || decision.isBlank()) {
            throw new IllegalArgumentException("decision is required (approve | discard)");
        }
        return switch (decision.strip().toLowerCase(Locale.ROOT)) {
            case "approve" -> draftResolutionService.approveDraft(draftId, extractStringList(rawEditedBubbles));
            case "discard" -> {
                if (rawEditedBubbles != null) {
                    throw new IllegalArgumentException("edited_bubbles cannot be set when decision is 'discard'");
                }
                yield draftResolutionService.discardDraft(draftId);
            }
            default -> throw new IllegalArgumentException(
                    "Unsupported decision '" + decision + "'; expected approve or discard");
        };
    }

    private static List<Long> extractOptionalPositiveLongList(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
            throw new IllegalArgumentException(field + " must be a non-empty array");
        }
        List<Long> ids = new ArrayList<>(col.size());
        for (Object item : col) {
            ids.add(requirePositiveLong(item, field + "[]"));
        }
        return ids;
    }

    private static List<String> extractStringList(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Collection<?> col)) {
            throw new IllegalArgumentException("edited_bubbles must be an array of strings");
        }
        List<String> list = new ArrayList<>(col.size());
        for (Object item : col) {
            if (item != null) {
                list.add(item.toString());
            }
        }
        return list;
    }

    private static List<String> extractStrictStringList(Object raw, String fieldName) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Collection<?> col)) {
            throw new IllegalArgumentException(fieldName + " must be an array of strings");
        }
        List<String> list = new ArrayList<>(col.size());
        for (Object item : col) {
            if (!(item instanceof String s)) {
                throw new IllegalArgumentException(fieldName + " must be an array of strings");
            }
            list.add(s);
        }
        return list;
    }

    private static Instant parseOptionalInstant(Object raw, String field) {
        String str = asString(raw);
        if (str == null || str.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(str.strip());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(field + " must be a valid ISO-8601 UTC timestamp: " + str);
        }
    }

    private static long requirePositiveLong(Object raw, String field) {
        Long val = asLong(raw);
        if (val == null || val <= 0) {
            throw new IllegalArgumentException(field + " must be a positive integer");
        }
        return val;
    }

    private static String asString(Object raw) {
        return raw == null ? null : raw.toString();
    }

    private static Integer asInteger(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(raw.toString().trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Expected integer value, got: " + raw);
        }
    }

    private static Long asLong(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(raw.toString().trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Boolean asBoolean(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(raw.toString().trim());
    }

    private static boolean requireBoolean(Object raw, String field) {
        Boolean val = asStrictBoolean(raw, field);
        if (val == null) {
            throw new IllegalArgumentException(field + " is required");
        }
        return val;
    }

    private static Boolean asStrictBoolean(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String s) {
            String trimmed = s.trim();
            if ("true".equalsIgnoreCase(trimmed)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(trimmed)) {
                return Boolean.FALSE;
            }
        }
        throw new IllegalArgumentException(field + " must be a boolean");
    }
}
