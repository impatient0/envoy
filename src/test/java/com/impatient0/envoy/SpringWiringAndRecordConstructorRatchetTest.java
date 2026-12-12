package com.impatient0.envoy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.stereotype.Component;

/**
 * Architectural ratchet enforcing {@code AGENTS.md} "Spring wiring & record shape discipline":
 *
 * <ul>
 *   <li>Every {@code src/main} Java {@code record} declares only its canonical constructor
 *       (compact constructors compile to that single canonical constructor).</li>
 *   <li>Every {@code src/main} Spring-managed class (carrying {@code @Component} directly or via
 *       meta-annotation, {@code @ConfigurationProperties}, or registered via a {@code @Bean}
 *       method on a {@code @Configuration} class — including concrete implementations of
 *       {@code @Bean}-returned interfaces and {@code FilterRegistrationBean<T>} targets) declares
 *       exactly one constructor.</li>
 * </ul>
 *
 * <p>Pre-existing violators are frozen in shrink-only allowlists below: adding a new violator or
 * leaving a fixed class in the allowlist both fail the test.
 */
class SpringWiringAndRecordConstructorRatchetTest {

    private static final String BASE_PACKAGE = "com.impatient0.envoy";

    /**
     * Pre-existing {@code src/main} records with non-canonical constructors.
     * Shrink-only: remove entries as cleanup slices fix them; never add new entries.
     */
    private static final Set<String> ALLOWED_MULTI_CTOR_RECORDS = Set.of(
            "com.impatient0.envoy.admin.AdminContactsController$ContactListResponse",
            "com.impatient0.envoy.admin.EnvoyAdminProperties",
            "com.impatient0.envoy.eval.HistoricalReplayEvaluator$EvalConfig",
            "com.impatient0.envoy.eval.ReplayMessagesDbReader$ReplayDataset",
            "com.impatient0.envoy.eval.ReplayReport",
            "com.impatient0.envoy.eval.ReplayReport$TurnResult",
            "com.impatient0.envoy.eval.ReplayReport$WindowSummary",
            "com.impatient0.envoy.eval.StyleTellAnalyzer$StyleMetrics",
            "com.impatient0.envoy.llm.LlmContentPart$ToolUsePart",
            "com.impatient0.envoy.llm.LlmParameterSchema$ArraySchema",
            "com.impatient0.envoy.llm.LlmParameterSchema$BooleanSchema",
            "com.impatient0.envoy.llm.LlmParameterSchema$IntegerSchema",
            "com.impatient0.envoy.llm.LlmParameterSchema$NumberSchema",
            "com.impatient0.envoy.llm.LlmParameterSchema$ObjectSchema",
            "com.impatient0.envoy.llm.LlmParameterSchema$StringSchema",
            "com.impatient0.envoy.llm.LlmRequest",
            "com.impatient0.envoy.llm.LlmToolCall",
            "com.impatient0.envoy.llm.LlmUsage",
            "com.impatient0.envoy.llm.ResolvedLlmRoute",
            "com.impatient0.envoy.mcp.InboxDialogSummary",
            "com.impatient0.envoy.mcp.InboxStatusQuery",
            "com.impatient0.envoy.mcp.MediaMetadata",
            "com.impatient0.envoy.mcp.OutboundBubble",
            "com.impatient0.envoy.mcp.ReadChatResponse",
            "com.impatient0.envoy.mcp.StickerEmojiContextResponse",
            "com.impatient0.envoy.mcp.StyleCandidateMessage",
            "com.impatient0.envoy.media.TgCadenceMediaClient$DownloadedMedia",
            "com.impatient0.envoy.mission.ContactControlService$ContactSummary",
            "com.impatient0.envoy.mission.MissionService$ContinuationUpdate",
            "com.impatient0.envoy.mission.MissionService$DispatchOutreachRequest",
            "com.impatient0.envoy.mission.MissionService$OutreachTarget",
            "com.impatient0.envoy.policy.PolicyCatalog",
            "com.impatient0.envoy.policy.PolicyCatalog$Defaults",
            "com.impatient0.envoy.policy.PolicyCatalog$Defaults$BurstSettle",
            "com.impatient0.envoy.policy.PolicyCatalog$Defaults$Focus",
            "com.impatient0.envoy.policy.PolicyCatalog$Defaults$StyleCurator",
            "com.impatient0.envoy.policy.PolicyCatalog$ModifierOverlay",
            "com.impatient0.envoy.policy.PolicyCatalog$PolicyPatch",
            "com.impatient0.envoy.policy.PolicyCatalog$PrimaryProfile",
            "com.impatient0.envoy.policy.PolicyOverrideService$ScopeProvenance",
            "com.impatient0.envoy.policy.ResolvedPolicy",
            "com.impatient0.envoy.runner.ChatActivityTracker$ChatActivity",
            "com.impatient0.envoy.runner.DialogTurnTrigger$DelayedBurstTrigger",
            "com.impatient0.envoy.runner.DialogTurnTrigger$ProactiveWakeTrigger",
            "com.impatient0.envoy.runner.EscalationRequest",
            "com.impatient0.envoy.runner.LastPromptSnapshotStore$TextBlock",
            "com.impatient0.envoy.runner.ResolvedPragmaticsProfile",
            "com.impatient0.envoy.simulator.MessagesDbTraceReader$TraceDataset",
            "com.impatient0.envoy.simulator.MessagesDbTraceReader$TraceMessage",
            "com.impatient0.envoy.simulator.OfflinePacingSimulator$SimulationConfig",
            "com.impatient0.envoy.state.ChatPragmaticsProfile",
            "com.impatient0.envoy.state.CuratedPragmaticsProfile",
            "com.impatient0.envoy.state.Directive",
            "com.impatient0.envoy.state.Mission",
            "com.impatient0.envoy.state.ScheduledWake",
            "com.impatient0.envoy.state.TurnTelemetry",
            "com.impatient0.envoy.state.TurnTelemetryRepository$TurnTelemetrySummary",
            "com.impatient0.envoy.webhook.ConnectorActivityCache$CachedConnectorState",
            "com.impatient0.envoy.webhook.HumanTakeoverWebhookPayload",
            "com.impatient0.envoy.webhook.IncomingBurstWebhookPayload",
            "com.impatient0.envoy.webhook.WebhookProperties",
            "com.impatient0.envoy.webhook.WebhookProperties$BurstSettleConfig");

    /**
     * Pre-existing {@code src/main} Spring-managed classes with more than one constructor.
     * Shrink-only: remove entries as cleanup slices fix them; never add new entries.
     */
    private static final Set<String> ALLOWED_MULTI_CTOR_SPRING_CLASSES = Set.of(
            "com.impatient0.envoy.admin.AdminContactsController",
            "com.impatient0.envoy.admin.AdminLoginRateLimiter",
            "com.impatient0.envoy.admin.AdminStickersController",
            "com.impatient0.envoy.honcho.HttpHonchoClient",
            "com.impatient0.envoy.honcho.PassiveHonchoSyncService",
            "com.impatient0.envoy.llm.LlmRouter",
            "com.impatient0.envoy.mcp.TgCadenceControlClient",
            "com.impatient0.envoy.mcp.TgCadenceReadOnlyClient",
            "com.impatient0.envoy.media.FfmpegMediaProcessor",
            "com.impatient0.envoy.media.ImageSummaryService",
            "com.impatient0.envoy.media.JailedDocumentStore",
            "com.impatient0.envoy.media.PeerDocumentExtractor",
            "com.impatient0.envoy.media.TavilyWebSearchClient",
            "com.impatient0.envoy.mission.ContactControlService",
            "com.impatient0.envoy.mission.DraftResolutionService",
            "com.impatient0.envoy.mission.MissionService",
            "com.impatient0.envoy.pacing.PacingAutoFitService",
            "com.impatient0.envoy.policy.PolicyResolver",
            "com.impatient0.envoy.policy.ReloadingPolicyCatalogProvider",
            "com.impatient0.envoy.policy.StaticPolicyCatalogProvider",
            "com.impatient0.envoy.policy.ToolpackShaper",
            "com.impatient0.envoy.runner.ChatActivityTracker",
            "com.impatient0.envoy.runner.DialogActorCoordinator",
            "com.impatient0.envoy.runner.DialogToolCatalog",
            "com.impatient0.envoy.runner.DialogTurnRunner",
            "com.impatient0.envoy.runner.LastPromptSnapshotStore",
            "com.impatient0.envoy.runner.StealthEscalationHandler",
            "com.impatient0.envoy.runner.StickerEmojiPragmaticsService",
            "com.impatient0.envoy.runner.StyleProfileCuratorService",
            "com.impatient0.envoy.scheduler.FocusPacingEngine",
            "com.impatient0.envoy.scheduler.LlmUrgencyClassifier",
            "com.impatient0.envoy.scheduler.MacroAvailabilityPlanner",
            "com.impatient0.envoy.scheduler.ScheduledWakeService",
            "com.impatient0.envoy.scheduler.TurnPacingClassifier",
            "com.impatient0.envoy.state.ComposingHoldRegistry",
            "com.impatient0.envoy.state.ContactSettingsService",
            "com.impatient0.envoy.state.TakeoverBlackoutRegistry",
            "com.impatient0.envoy.webhook.ConnectorActivityCache",
            "com.impatient0.envoy.webhook.HermesWebhookClient",
            "com.impatient0.envoy.webhook.IncomingBurstSettler");

    @Test
    void mainRecordsDeclareOnlyCanonicalConstructor() throws Exception {
        Set<Class<?>> allMainClasses = loadMainClasses();
        Set<String> actualViolators = new TreeSet<>();
        for (Class<?> clazz : allMainClasses) {
            if (clazz.isRecord() && clazz.getDeclaredConstructors().length != 1) {
                actualViolators.add(clazz.getName());
            }
        }

        Set<String> unexpected = new TreeSet<>(actualViolators);
        unexpected.removeAll(ALLOWED_MULTI_CTOR_RECORDS);

        Set<String> stale = new TreeSet<>(ALLOWED_MULTI_CTOR_RECORDS);
        stale.removeAll(actualViolators);

        assertThat(unexpected)
                .as("New src/main records with non-canonical constructors are forbidden (AGENTS.md)")
                .isEmpty();
        assertThat(stale)
                .as("Remove fixed records from ALLOWED_MULTI_CTOR_RECORDS (ratchet is shrink-only)")
                .isEmpty();
    }

    @Test
    void springManagedClassesDeclareExactlyOneConstructor() throws Exception {
        Set<Class<?>> allMainClasses = loadMainClasses();
        Set<Class<?>> springManaged = discoverSpringManagedClasses(allMainClasses);

        Set<String> actualViolators = new TreeSet<>();
        for (Class<?> clazz : springManaged) {
            if (clazz.getDeclaredConstructors().length != 1) {
                actualViolators.add(clazz.getName());
            }
        }

        Set<String> unexpected = new TreeSet<>(actualViolators);
        unexpected.removeAll(ALLOWED_MULTI_CTOR_SPRING_CLASSES);

        Set<String> stale = new TreeSet<>(ALLOWED_MULTI_CTOR_SPRING_CLASSES);
        stale.removeAll(actualViolators);

        assertThat(unexpected)
                .as("New src/main Spring-managed classes with multiple constructors are forbidden (AGENTS.md)")
                .isEmpty();
        assertThat(stale)
                .as("Remove fixed classes from ALLOWED_MULTI_CTOR_SPRING_CLASSES (ratchet is shrink-only)")
                .isEmpty();
    }

    private static Set<Class<?>> discoverSpringManagedClasses(Set<Class<?>> allMainClasses) {
        Set<Class<?>> managed = new LinkedHashSet<>();
        Set<Class<?>> beanReturnedInterfaces = new LinkedHashSet<>();

        for (Class<?> clazz : allMainClasses) {
            if (isConcreteManagedCandidate(clazz)) {
                MergedAnnotations annotations = MergedAnnotations.from(clazz);
                if (annotations.isPresent(Component.class)
                        || annotations.isPresent(ConfigurationProperties.class)) {
                    managed.add(clazz);
                }
            }
            if (MergedAnnotations.from(clazz).isPresent(Configuration.class)) {
                for (Method method : clazz.getDeclaredMethods()) {
                    if (!MergedAnnotations.from(method).isPresent(Bean.class)) {
                        continue;
                    }
                    Class<?> returnType = method.getReturnType();
                    if (FilterRegistrationBean.class.isAssignableFrom(returnType)) {
                        Class<?> filterClass = extractFirstTypeArg(method.getGenericReturnType());
                        if (filterClass != null && isConcreteManagedCandidate(filterClass)) {
                            managed.add(filterClass);
                        }
                        continue;
                    }
                    if (!returnType.getName().startsWith(BASE_PACKAGE + ".")) {
                        continue;
                    }
                    if (returnType.isInterface()) {
                        beanReturnedInterfaces.add(returnType);
                    } else if (isConcreteManagedCandidate(returnType)) {
                        managed.add(returnType);
                    }
                }
            }
        }

        if (!beanReturnedInterfaces.isEmpty()) {
            for (Class<?> clazz : allMainClasses) {
                if (!isConcreteManagedCandidate(clazz)) {
                    continue;
                }
                for (Class<?> iface : beanReturnedInterfaces) {
                    if (iface.isAssignableFrom(clazz)) {
                        managed.add(clazz);
                        break;
                    }
                }
            }
        }

        return managed;
    }

    private static Class<?> extractFirstTypeArg(Type genericReturnType) {
        if (genericReturnType instanceof ParameterizedType pt) {
            Type[] args = pt.getActualTypeArguments();
            if (args.length > 0 && args[0] instanceof Class<?> argClass) {
                return argClass;
            }
        }
        return null;
    }

    private static boolean isConcreteManagedCandidate(Class<?> clazz) {
        if (clazz.isInterface()
                || clazz.isRecord()
                || clazz.isEnum()
                || clazz.isAnnotation()
                || clazz.isAnonymousClass()
                || clazz.isLocalClass()
                || clazz.isSynthetic()
                || Modifier.isAbstract(clazz.getModifiers())) {
            return false;
        }
        return clazz.getName().startsWith(BASE_PACKAGE + ".");
    }

    private static Set<Class<?>> loadMainClasses() throws IOException, URISyntaxException, ClassNotFoundException {
        Path classesRoot = Path.of(EnvoyApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path baseDir = classesRoot.resolve(BASE_PACKAGE.replace('.', '/'));
        assertThat(baseDir).as("Compiled main classes directory").isDirectory();

        ClassLoader cl = EnvoyApplication.class.getClassLoader();
        Set<Class<?>> result = new LinkedHashSet<>();
        try (Stream<Path> walk = Files.walk(baseDir)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".class")).toList()) {
                String rel = classesRoot.relativize(file).toString();
                String className = rel.substring(0, rel.length() - ".class".length())
                        .replace('/', '.')
                        .replace('\\', '.');
                if (className.endsWith(".package-info") || className.endsWith(".module-info")) {
                    continue;
                }
                result.add(Class.forName(className, false, cl));
            }
        }
        return result;
    }
}
