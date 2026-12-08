package com.impatient0.envoy.mission;

import com.impatient0.envoy.mcp.DialogMcpClientFactory;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.MissionRepository;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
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
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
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

    // Owner Control Protocol §4: Keep the 3-actor ontology (owner vs. driving agent vs. Envoy) explicit and control-plane-neutral.
    static final String ENVOY_MCP_SERVER_INSTRUCTIONS =
            "Envoy is an autonomous per-dialog Telegram DM proxy acting on behalf of the human owner. "
                    + "Keep the three actors distinct: the human owner, the driving agent (you, the MCP/webhook control plane), "
                    + "and Envoy (the separate DM proxy replying in the owner's voice). "
                    + "Questions from Telegram contacts are addressed to the human owner, never to the driving agent or Envoy; "
                    + "escalations, shadow drafts, and mission updates report actions taken by Envoy. "
                    + "The driving agent does not send Telegram messages or author shadow drafts directly: "
                    + "use approve_draft/discard_draft only for Envoy-created pending shadow drafts, "
                    + "set_chat_directive/dispatch_outreach to instruct Envoy to message contacts, "
                    + "and update_contact_settings/pause_chat/resume_chat to manage per-chat autonomy.";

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
            DirectiveRepository directiveRepository,
            MissionService missionService,
            ObjectProvider<LiveMonitorEventBus> liveMonitorEventBusProvider,
            JsonMapper jsonMapper,
            Clock clock) {
        return new DraftResolutionService(
                shadowDraftRepository,
                controlClient,
                dialogClientFactory::open,
                mcpProperties,
                tokenTtlSec,
                directiveRepository,
                missionService,
                liveMonitorEventBusProvider.getIfAvailable(),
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
            ObjectProvider<PolicyOverrideService> policyOverrideServiceProvider,
            ObjectProvider<TgCadenceReadOnlyOperations> tgCadenceReadOnlyProvider,
            ObjectProvider<IncomingBurstSettler> burstSettlerProvider,
            ObjectProvider<ScheduledWakeService> wakeServiceProvider,
            ObjectProvider<DialogActorCoordinator> coordinatorProvider,
            ObjectProvider<TgCadenceControlClient> controlClientProvider,
            ObjectProvider<MediaArtifactRepository> mediaArtifactRepositoryProvider,
            ObjectProvider<Clock> clockProvider) {
        // Resolve settler, wake service, & coordinator lazily at pause time to avoid Spring constructor cycles (ADR 0006 §5, ADR 0009 §3).
        return new ContactControlService(
                contactSettingsService,
                policyResolver,
                policyOverrideServiceProvider.getIfAvailable(),
                tgCadenceReadOnlyProvider.getIfAvailable(),
                chatId -> {
                    IncomingBurstSettler settler = burstSettlerProvider.getIfAvailable();
                    if (settler != null) {
                        settler.cancelPendingBurst(chatId);
                    }
                    ScheduledWakeService wakeService = wakeServiceProvider.getIfAvailable();
                    if (wakeService != null) {
                        wakeService.cancelAllPendingWakes(chatId);
                    }
                },
                chatId -> {
                    DialogActorCoordinator coordinator = coordinatorProvider.getIfAvailable();
                    if (coordinator != null) {
                        coordinator.cancelChat(chatId);
                    }
                },
                controlClientProvider.getIfAvailable(),
                mediaArtifactRepositoryProvider.getIfAvailable(),
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    @ConditionalOnMissingBean(LiveContactService.class)
    public LiveContactService liveContactService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            DialogActorCoordinator coordinator,
            ObjectProvider<ChatActivityTracker> activityTrackerProvider,
            ObjectProvider<IncomingBurstSettler> burstSettlerProvider,
            CacheSessionStore sessionStore,
            ObjectProvider<LastPromptSnapshotStore> promptSnapshotStoreProvider,
            FocusPacingEngine focusPacingEngine,
            ObjectProvider<ScheduledWakeService> wakeServiceProvider,
            ScheduledWakeRepository wakeRepository,
            ShadowDraftRepository shadowDraftRepository,
            DirectiveRepository directiveRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            ObjectProvider<MediaArtifactRepository> mediaArtifactRepositoryProvider,
            ObjectProvider<TgCadenceReadOnlyOperations> tgCadenceReadOnlyProvider,
            ObjectProvider<TgCadenceControlClient> controlClientProvider,
            ObjectProvider<ConnectorActivityCache> connectorActivityCacheProvider,
            ObjectProvider<LiveMonitorEventBus> liveMonitorEventBusProvider,
            ObjectProvider<ComposingHoldRegistry> composingHoldRegistryProvider,
            ObjectProvider<TakeoverBlackoutRegistry> takeoverBlackoutRegistryProvider,
            ObjectProvider<MacroAvailabilityPlanner> availabilityPlannerProvider,
            ObjectProvider<RunnerProperties> runnerPropertiesProvider,
            JsonMapper jsonMapper,
            Clock clock) {
        return new LiveContactService(
                contactSettingsService,
                policyResolver,
                coordinator,
                activityTrackerProvider.getIfAvailable(),
                burstSettlerProvider.getIfAvailable(),
                sessionStore,
                promptSnapshotStoreProvider.getIfAvailable(),
                focusPacingEngine,
                wakeServiceProvider.getIfAvailable(),
                wakeRepository,
                shadowDraftRepository,
                directiveRepository,
                turnTelemetryRepository,
                mediaArtifactRepositoryProvider.getIfAvailable(),
                tgCadenceReadOnlyProvider.getIfAvailable(),
                controlClientProvider.getIfAvailable(),
                connectorActivityCacheProvider.getIfAvailable(),
                liveMonitorEventBusProvider.getIfAvailable(),
                composingHoldRegistryProvider.getIfAvailable(),
                takeoverBlackoutRegistryProvider.getIfAvailable(),
                availabilityPlannerProvider.getIfAvailable(),
                runnerPropertiesProvider.getIfAvailable(RunnerProperties::new),
                jsonMapper,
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
            PolicyCatalogProvider policyCatalogProvider,
            JsonMapper jsonMapper) {
        McpJsonMapper mcpMapper = new JacksonMcpJsonMapper(jsonMapper);
        List<McpStatelessServerFeatures.SyncToolSpecification> specs = List.of(
                // Owner Control Protocol v1.1 §4 / ADR 0006 §5: Envoy-owned contact-management tools.
                buildTool(
                        "list_contacts",
                        "List Envoy-configured contacts (optionally merging unconfigured visible tg-cadence dialogs, enriching dialog metadata, and reconciling last_human_message_at).",
                        schema(
                                orderedMap(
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
                        args -> Map.of("contacts", contactControlService.listContacts(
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
                        "pause_chat",
                        "Pause Envoy autonomy for a chat_id, cancel pending Envoy burst-settling and wakes, and call tg-cadence cancel_outbound_jobs.",
                        schema(
                                orderedMap(
                                        "chat_id", orderedMap(
                                                "type", "integer",
                                                "description", "Positive Telegram chat_id to pause."),
                                        "reason", orderedMap(
                                                "type", "string",
                                                "description", "Required non-blank pause reason.")),
                                List.of("chat_id", "reason")),
                        annotations("Pause Chat", false, false, true),
                        args -> contactControlService.pauseChat(
                                requirePositiveLong(args.get("chat_id"), "chat_id"),
                                asString(args.get("reason"))),
                        jsonMapper),
                buildTool(
                        "resume_chat",
                        "Clear Envoy autonomy_paused latch for a chat_id (idempotent).",
                        schema(
                                Map.of("chat_id", orderedMap(
                                        "type", "integer",
                                        "description", "Positive Telegram chat_id to resume.")),
                                List.of("chat_id")),
                        annotations("Resume Chat", false, false, true),
                        args -> contactControlService.resumeChat(
                                requirePositiveLong(args.get("chat_id"), "chat_id")),
                        jsonMapper),
                buildTool(
                        "check_contacts_eligibility",
                        "Batch-check whether contacts are eligible for autonomous or shadow-draft outreach based on Envoy contact settings, policy mode, pause state, and availability windows.",
                        schema(
                                Map.of("chat_ids", Map.of(
                                        "type", "array",
                                        "items", Map.of("type", "integer"),
                                        "description", "Telegram chat_id integers to inspect.")),
                                List.of("chat_ids")),
                        annotations("Check Contacts Eligibility", true, false, true),
                        args -> {
                            List<Long> chatIds = extractLongList(args.get("chat_ids"));
                            return Map.of("contacts", missionService.checkContactsEligibility(chatIds));
                        },
                        jsonMapper),
                buildTool(
                        "dispatch_outreach",
                        "Dispatch a multi-contact outreach mission with all-or-nothing pre-flight eligibility checks, required definition_of_done, optional one_shot fire-and-forget mode, completion policy, and staggered wakes.",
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
                                                                        "one_shot", Map.of("type", List.of("boolean", "null"))),
                                                                List.of("chat_id")))),
                                                "description", "Target chat_ids or {chat_id, objective?, definition_of_done?, one_shot?} override objects."),
                                        "objective", Map.of("type", "string", "description", "Shared mission objective."),
                                        "definition_of_done", Map.of("type", "string", "description", "Required non-blank condition before Envoy may resolve a target directive (still overridable per target with a non-blank value)."),
                                        "one_shot", Map.of("type", List.of("boolean", "null"), "description", "Set true for fire-and-forget announcements or verbatim sends requiring no peer confirmation (auto-resolves as confirmed on send_message or approved shadow_draft); leave false (default) for reply-awaiting outreach requiring post-directive peer evidence."),
                                        "completion_mode", Map.of("type", List.of("string", "null"), "description", "collect_all | require_all_confirmed | quorum_confirmed | first_confirmed."),
                                        "quorum_count", Map.of("type", List.of("integer", "null"), "description", "Required confirmations when completion_mode is quorum_confirmed."),
                                        "urgency", Map.of("type", List.of("string", "null"), "description", "normal (default, clamps to availability_windows/quiet hours) | urgent (short delay, clamps to availability_windows/quiet hours) | immediate (bypasses quiet hours; use only when owner explicitly wants to message right now during quiet hours)."),
                                        "allow_shadow_drafts", Map.of("type", List.of("boolean", "null"), "description", "Allow shadow_draft/read-only targets instead of rejecting."),
                                        "notify_on_progress", Map.of("type", List.of("boolean", "null"), "description", "Emit directive_resolved webhooks as each contact answers."),
                                        "context_notes", Map.of("type", List.of("string", "null"), "description", "Optional extra context for the outreach."),
                                        "deadline_at", Map.of("type", List.of("string", "null"), "description", "Optional ISO-8601 UTC deadline timestamp.")),
                                List.of("targets", "objective", "definition_of_done")),
                        annotations("Dispatch Outreach Mission", false, false, false),
                        args -> missionService.dispatchOutreach(parseDispatchRequest(args)),
                        jsonMapper),
                buildTool(
                        "continue_mission",
                        "Issue round-2 follow-up instructions for specific contacts under an existing mission and schedule staggered wakes.",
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
                                                                "one_shot", Map.of("type", List.of("boolean", "null"), "description", "Set true for fire-and-forget sends requiring no peer confirmation; defaults to false.")),
                                                        List.of("chat_id"))),
                                        "deadline_at", Map.of("type", List.of("string", "null")),
                                        "urgency", Map.of("type", List.of("string", "null"), "description", "normal | urgent (both clamp to availability_windows/quiet hours) | immediate (bypasses quiet hours; use only when owner explicitly wants to message right now during quiet hours). Defaults to existing mission urgency."),
                                        "allow_shadow_drafts", Map.of("type", List.of("boolean", "null"))),
                                List.of("mission_id", "updates")),
                        annotations("Continue Mission", false, false, false),
                        args -> missionService.continueMission(
                                asString(args.get("mission_id")),
                                parseContinuationUpdates(args.get("updates")),
                                parseOptionalInstant(args.get("deadline_at"), "deadline_at"),
                                asString(args.get("urgency")),
                                Boolean.TRUE.equals(asBoolean(args.get("allow_shadow_drafts")))),
                        jsonMapper),
                buildTool(
                        "cancel_mission",
                        "Cancel an active mission, cancel pending proactive wakes, and emit a mission_completed report with outcome=cancelled.",
                        schema(
                                orderedMap(
                                        "mission_id", Map.of("type", "string"),
                                        "reason", Map.of("type", List.of("string", "null"))),
                                List.of("mission_id")),
                        annotations("Cancel Mission", false, true, true),
                        args -> missionService.cancelMission(
                                asString(args.get("mission_id")), asString(args.get("reason"))),
                        jsonMapper),
                buildTool(
                        "set_chat_directive",
                        "Attach a standalone standing directive to a single chat with required definition_of_done and optional one_shot fire-and-forget auto-completion, optionally scheduling a proactive wake.",
                        schema(
                                orderedMap(
                                        "chat_id", Map.of("type", "integer"),
                                        "instruction", Map.of("type", "string"),
                                        "definition_of_done", Map.of("type", "string", "description", "Required non-blank condition before Envoy may resolve the directive."),
                                        "one_shot", Map.of("type", List.of("boolean", "null"), "description", "Set true for fire-and-forget announcements or verbatim sends requiring no peer reply (auto-resolves on send_message or approved shadow_draft); leave false (default) when awaiting a peer reply."),
                                        "deadline_at", Map.of("type", List.of("string", "null")),
                                        "trigger_proactive_wake", Map.of("type", List.of("boolean", "null"), "description", "Set true to schedule a proactive wake for this directive (subject to urgency and availability_windows); leave false to wait for the next incoming message."),
                                        "urgency", Map.of("type", List.of("string", "null"), "description", "normal (default, clamps to availability_windows/quiet hours) | urgent (short delay, clamps to availability_windows/quiet hours) | immediate (bypasses quiet hours; use only when owner explicitly wants to message right now during quiet hours).")),
                                List.of("chat_id", "instruction", "definition_of_done")),
                        annotations("Set Chat Directive", false, false, false),
                        args -> missionService.setChatDirective(
                                requirePositiveLong(args.get("chat_id"), "chat_id"),
                                asString(args.get("instruction")),
                                asString(args.get("definition_of_done")),
                                Boolean.TRUE.equals(asBoolean(args.get("one_shot"))),
                                parseOptionalInstant(args.get("deadline_at"), "deadline_at"),
                                Boolean.TRUE.equals(asBoolean(args.get("trigger_proactive_wake"))),
                                asString(args.get("urgency"))),
                        jsonMapper),
                buildTool(
                        "clear_chat_directive",
                        "Clear an active standing directive by directive_id and cancel any pending proactive wake for it.",
                        schema(
                                Map.of("directive_id", Map.of("type", "string")),
                                List.of("directive_id")),
                        annotations("Clear Chat Directive", false, true, true),
                        args -> missionService.clearChatDirective(asString(args.get("directive_id"))),
                        jsonMapper),
                buildTool(
                        "list_missions",
                        "List Envoy missions, optionally filtered by status (active, completed, failed, deadline_exceeded, cancelled).",
                        schema(
                                Map.of("status", Map.of("type", List.of("string", "null"))),
                                List.of()),
                        annotations("List Missions", true, false, true),
                        args -> Map.of("missions", missionService.listMissions(asString(args.get("status")))),
                        jsonMapper),
                buildTool(
                        "get_mission_status",
                        "Fetch detailed status and per-contact directive outcomes for a specific mission_id.",
                        schema(
                                Map.of("mission_id", Map.of("type", "string")),
                                List.of("mission_id")),
                        annotations("Get Mission Status", true, false, true),
                        args -> missionService.getMissionStatus(asString(args.get("mission_id"))),
                        jsonMapper),
                buildTool(
                        "approve_draft",
                        "Approve a pending shadow draft (optionally replacing its bubbles) and send it via tg-cadence /mcp/dialog.",
                        schema(
                                orderedMap(
                                        "draft_id", Map.of("type", "string"),
                                        "edited_bubbles", Map.of(
                                                "type", List.of("array", "null"),
                                                "items", Map.of("type", "string"))),
                                List.of("draft_id")),
                        annotations("Approve Shadow Draft", false, false, false),
                        args -> draftResolutionService.approveDraft(
                                asString(args.get("draft_id")), extractStringList(args.get("edited_bubbles"))),
                        jsonMapper),
                buildTool(
                        "discard_draft",
                        "Discard a pending shadow draft without sending anything to Telegram.",
                        schema(
                                Map.of("draft_id", Map.of("type", "string")),
                                List.of("draft_id")),
                        annotations("Discard Shadow Draft", false, true, true),
                        args -> draftResolutionService.discardDraft(asString(args.get("draft_id"))),
                        jsonMapper),
                buildTool(
                        "get_envoy_status",
                        "Return active CacheSession/actor counts, pending wakes/drafts/missions, and 24h token/cache-hit/cost telemetry.",
                        schema(Map.of(), List.of()),
                        annotations("Get Envoy Status", true, false, true),
                        args -> envoyStatusService.getEnvoyStatus(),
                        jsonMapper),
                buildTool(
                        "reload_policies",
                        "Atomically reload config/policies.yaml and recompose active SQLite policy_overrides into Envoy's live PolicyCatalog snapshot, retaining the last valid catalog on error.",
                        schema(Map.of(), List.of()),
                        annotations("Reload Policies", false, false, true),
                        args -> policyCatalogProvider.reload(),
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

    private static MissionService.DispatchOutreachRequest parseDispatchRequest(Map<String, Object> args) {
        List<MissionService.OutreachTarget> targets = parseOutreachTargets(args.get("targets"));
        return new MissionService.DispatchOutreachRequest(
                targets,
                asString(args.get("objective")),
                asString(args.get("definition_of_done")),
                Boolean.TRUE.equals(asBoolean(args.get("one_shot"))),
                asString(args.get("completion_mode")),
                asInteger(args.get("quorum_count")),
                asString(args.get("urgency")),
                Boolean.TRUE.equals(asBoolean(args.get("allow_shadow_drafts"))),
                Boolean.TRUE.equals(asBoolean(args.get("notify_on_progress"))),
                asString(args.get("context_notes")),
                parseOptionalInstant(args.get("deadline_at"), "deadline_at"));
    }

    private static List<MissionService.OutreachTarget> parseOutreachTargets(Object raw) {
        if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
            throw new IllegalArgumentException("targets must be a non-empty array");
        }
        List<MissionService.OutreachTarget> targets = new ArrayList<>(col.size());
        for (Object item : col) {
            if (item instanceof Number n) {
                targets.add(new MissionService.OutreachTarget(n.longValue(), null, null, null));
            } else if (item instanceof Map<?, ?> map) {
                long chatId = requirePositiveLong(map.get("chat_id"), "targets[].chat_id");
                String obj = asString(map.get("objective"));
                String dod = asString(map.get("definition_of_done"));
                Boolean oneShot = asBoolean(map.get("one_shot"));
                targets.add(new MissionService.OutreachTarget(chatId, obj, dod, oneShot));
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
            Boolean oneShot = asBoolean(map.get("one_shot"));
            updates.add(new MissionService.ContinuationUpdate(chatId, instruction, dod, oneShot));
        }
        return updates;
    }

    private static List<Long> extractLongList(Object raw) {
        if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
            throw new IllegalArgumentException("chat_ids must be a non-empty array");
        }
        List<Long> ids = new ArrayList<>(col.size());
        for (Object item : col) {
            ids.add(requirePositiveLong(item, "chat_ids[]"));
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
