package com.impatient0.envoy.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.policy.CompositePolicyCatalogProvider.QuarantineWarning;
import com.impatient0.envoy.policy.PolicyChangeListener.PolicyChangeEvent;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.policy.PolicyOverrideService.FieldProvenance;
import com.impatient0.envoy.policy.PolicyOverrideService.PolicySnapshotView;
import com.impatient0.envoy.policy.PolicyOverrideService.ResolvedChatProvenance;
import com.impatient0.envoy.policy.PolicyOverrideService.ScopeProvenance;
import com.impatient0.envoy.policy.PolicyOverrideService.SourceTier;
import com.impatient0.envoy.state.PolicyOverride;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.DoubleNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.StringNode;

class CompositePolicyCatalogProviderIntegrationTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private Path policyFile;
    private DataSource dataSource;
    private Jdbi jdbi;
    private PolicyOverrideRepository overrideRepo;
    private PolicyLoader policyLoader;
    private MutableClock clock;
    private ReloadingPolicyCatalogProvider reloadingProvider;
    private CompositePolicyCatalogProvider compositeProvider;
    private PolicyOverrideService overrideService;
    private PolicyResolver resolver;
    private List<PolicyChangeEvent> recordedEvents;

    @BeforeEach
    void setUp() throws Exception {
        policyFile = tempDir.resolve("policies.yaml");
        String seeded = Files.readString(Path.of("config/policies.yaml"), StandardCharsets.UTF_8)
                .replace(
                        "chat_overrides: {}",
                        """
                        chat_overrides:
                          700:
                            stt_model: openai/whisper-large-v3
                            mode: shadow_draft
                        """);
        Files.writeString(policyFile, seeded, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(1_000_000L));

        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("composite-policy.db");
        StateConfiguration stateConfig = new StateConfiguration();
        dataSource = stateConfig.dataSource(jdbcUrl, 2, "composite-policy-test");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        jdbi = stateConfig.jdbi(dataSource);
        overrideRepo = stateConfig.policyOverrideRepository(jdbi);
        policyLoader = new PolicyLoader();
        clock = new MutableClock(Instant.parse("2026-12-02T10:00:00Z"));
        reloadingProvider = ReloadingPolicyCatalogProvider.fromPath(policyFile, policyLoader, clock);
        compositeProvider = new CompositePolicyCatalogProvider(
                reloadingProvider, overrideRepo, stateConfig.styleLibraryRepository(jdbi), policyLoader, JSON_MAPPER, clock);
        recordedEvents = new ArrayList<>();
        compositeProvider.addListener(recordedEvents::add);
        overrideService = new PolicyOverrideService(
                compositeProvider, overrideRepo, policyLoader, jdbi, JSON_MAPPER, clock);
        resolver = new PolicyResolver(compositeProvider);
    }

    @AfterEach
    void tearDown() {
        if (dataSource instanceof HikariDataSource hikari) {
            hikari.close();
        }
    }

    @Test
    void patchesAllFourTiersAtomicallyValidatesBeforeCommitAndSupportsResetsAndAllowlist() {
        // 1. Atomic multi-field patches across defaults, primary_profile, modifier, and chat.
        overrideService.patchScope(
                ScopeType.DEFAULTS,
                "global",
                Map.of(
                        "focus.half_life", StringNode.valueOf("3m"),
                        "style_sample_turns", IntNode.valueOf(12)),
                "admin");
        overrideService.patchScope(
                ScopeType.PRIMARY_PROFILE,
                "friend",
                Map.of(
                        "model", StringNode.valueOf("anthropic/claude-sonnet-5.5"),
                        "instructions", JSON_MAPPER.createArrayNode().add("Custom friend rule")),
                "admin");
        overrideService.patchScope(
                ScopeType.MODIFIER,
                "vip",
                Map.of("reasoning_effort", StringNode.valueOf("high")),
                "admin");
        overrideService.patchScope(
                ScopeType.CHAT,
                "700",
                Map.of(
                        "mode", StringNode.valueOf("autonomous"),
                        "instructions", JSON_MAPPER.createArrayNode().add("Chat 700 rule")),
                "admin");

        assertThat(compositeProvider.current().defaults().focus().halfLife())
                .isEqualTo(Duration.ofMinutes(3));
        ResolvedPolicy resolved700 = resolver.resolve(700L, List.of("friend", "vip"));
        assertThat(resolved700.model()).isEqualTo("anthropic/claude-sonnet-5.5");
        assertThat(resolved700.styleSampleTurns()).isEqualTo(12);
        assertThat(resolved700.reasoningEffort()).isEqualTo(ReasoningEffort.HIGH);
        assertThat(resolved700.mode()).isEqualTo(PolicyMode.AUTONOMOUS);
        // YAML chat_overrides[700].stt_model stays intact alongside SQLite overrides on chat 700.
        assertThat(resolved700.sttModel()).isEqualTo("openai/whisper-large-v3");
        // Overriding friend.instructions replaces YAML friend.instructions, then composes additively with chat 700.
        assertThat(resolved700.instructions()).containsExactly("Custom friend rule", "Chat 700 rule");
        assertThat(recordedEvents).hasSize(4);
        assertThat(recordedEvents.getLast().kind()).isEqualTo(PolicyChangeEvent.Kind.OVERRIDE_UPDATED);
        assertThat(recordedEvents.getLast().chatId()).isEqualTo(700L);

        // 2. Reject invalid mutations BEFORE committing anything to SQLite.
        long countBeforeFailed = overrideRepo.countAll();
        Map<String, JsonNode> badBatch = new LinkedHashMap<>();
        badBatch.put("typing_patience", DoubleNode.valueOf(0.9));
        badBatch.put("pickup_curve.min_delay", StringNode.valueOf("30m")); // > baseline max_delay (20m)
        assertThatThrownBy(() -> overrideService.patchScope(ScopeType.PRIMARY_PROFILE, "friend", badBatch, "admin"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_delay");
        assertThat(overrideRepo.countAll()).isEqualTo(countBeforeFailed);
        assertThat(resolver.resolve(101L, List.of("friend")).typingPatience()).isEqualTo(0.65);

        assertThatThrownBy(() -> overrideService.patchScope(
                        ScopeType.CHAT,
                        "101",
                        Map.of("media_rules.document.allowed_extensions", JSON_MAPPER.createArrayNode().add(".exe")),
                        "admin"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("dangerous extension");

        assertThatThrownBy(() -> overrideService.patchScope(
                        ScopeType.PRIMARY_PROFILE,
                        "untagged",
                        Map.of("mode", StringNode.valueOf("autonomous")),
                        "admin"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("untagged");

        // 3. Allowlisted subset patch/clear for /mcp reuse.
        overrideService.patchAndClearAllowlistedChatScope(
                700L,
                Map.of(
                        "pickup_curve.availability_windows",
                        JSON_MAPPER.createArrayNode().add("11:00-19:00"),
                        "pickup_curve.allow_emergency_quiet_hours_bypass",
                        JSON_MAPPER.booleanNode(false)),
                Set.of("instructions"),
                PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS,
                "mcp");
        ResolvedPolicy afterMcp = resolver.resolve(700L, List.of("friend"));
        assertThat(afterMcp.availabilityWindows()).containsExactly(AvailabilityWindow.parse("11:00-19:00"));
        assertThat(afterMcp.pickupCurve().allowEmergencyQuietHoursBypass()).isFalse();
        assertThat(afterMcp.instructions()).containsExactly("Custom friend rule");

        assertThatThrownBy(() -> overrideService.patchAndClearAllowlistedChatScope(
                        700L,
                        Map.of("toolpack", StringNode.valueOf("client")),
                        Set.of(),
                        PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS,
                        "mcp"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("not writable");
        assertThatThrownBy(() -> overrideService.patchAndClearAllowlistedChatScope(
                        700L,
                        Map.of("instructions", JSON_MAPPER.createArrayNode().add("x")),
                        Set.of("instructions"),
                        PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS,
                        "mcp"))
                .isInstanceOf(IllegalArgumentException.class);

        // 4. Single-field reset and full scope reset.
        overrideService.resetField(ScopeType.CHAT, "700", "mode");
        assertThat(resolver.resolve(700L, List.of("friend")).mode()).isEqualTo(PolicyMode.SHADOW_DRAFT);
        overrideService.resetScope(ScopeType.PRIMARY_PROFILE, "friend");
        assertThat(resolver.resolve(700L, List.of("friend")).model()).isEqualTo("moonshotai/kimi-k3.1-pro");
        assertThat(overrideRepo.findByScope("primary_profile", "friend")).isEmpty();
    }

    @Test
    void preservesOverridesAcrossMtimeHotReloadAndRetainsValidSnapshotOnBrokenYaml() throws Exception {
        overrideService.patchScope(
                ScopeType.CHAT,
                "101",
                Map.of("mode", StringNode.valueOf("observe_only")),
                "admin");
        overrideService.patchScope(
                ScopeType.DEFAULTS,
                "global",
                Map.of("typing_patience", DoubleNode.valueOf(0.88)),
                "admin");
        recordedEvents.clear();

        // Update YAML baseline on disk with new mtime.
        String updated = Files.readString(policyFile, StandardCharsets.UTF_8)
                .replace("model: moonshotai/kimi-k3.1-pro", "model: google/gemini-3-pro");
        Files.writeString(policyFile, updated, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(2_000_000L));

        ResolvedPolicy afterMtime = resolver.resolve(101L, List.of("friend"));
        assertThat(afterMtime.model()).isEqualTo("google/gemini-3-pro");
        assertThat(afterMtime.mode()).isEqualTo(PolicyMode.OBSERVE_ONLY);
        assertThat(afterMtime.typingPatience()).isEqualTo(0.88);
        assertThat(recordedEvents)
                .extracting(PolicyChangeEvent::kind)
                .contains(PolicyChangeEvent.Kind.CATALOG_RELOADED);

        // Write broken YAML -> composite provider retains previous valid composed catalog.
        Files.writeString(policyFile, "primary_profiles:\n  untagged: [broken", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(3_000_000L));

        PolicyCatalogProvider.ReloadResult failed = compositeProvider.reload();
        assertThat(failed.reloaded()).isFalse();
        assertThat(failed.error()).contains("Invalid policy YAML");
        ResolvedPolicy retained = resolver.resolve(101L, List.of("friend"));
        assertThat(retained.model()).isEqualTo("google/gemini-3-pro");
        assertThat(retained.mode()).isEqualTo(PolicyMode.OBSERVE_ONLY);
    }

    @Test
    void quarantinesOnlyInvalidRowsOnUpstreamYamlDriftAndColdRestart() throws Exception {
        // Persist valid coupled pair (min_delay=25m, max_delay=30m) + toolpack + client model + stale modifier row.
        overrideService.patchScope(
                ScopeType.PRIMARY_PROFILE,
                "friend",
                Map.of(
                        "pickup_curve.min_delay", StringNode.valueOf("25m"),
                        "pickup_curve.max_delay", StringNode.valueOf("30m"),
                        "toolpack", StringNode.valueOf("client")),
                "admin");
        overrideService.patchScope(
                ScopeType.PRIMARY_PROFILE,
                "colleague",
                Map.of("toolpack", StringNode.valueOf("colleague")),
                "admin");
        overrideRepo.upsert(new PolicyOverride(
                "chat", "101", "unknown_field", "\"bad\"", clock.instant(), "legacy"));

        // Upstream YAML removes 'client' toolpack and 'instant_pickup' modifier while tightening colleague.
        // Add an override referencing removed 'client' toolpack directly via SQLite (simulating pre-existing row before YAML edit).
        String driftedYaml = Files.readString(policyFile, StandardCharsets.UTF_8)
                .replace("toolpack: client", "toolpack: colleague")
                .replaceFirst("(?m)^  client:\\n(?:(?:    [^\\n]*)?\\n)*?(?=^primary_profiles:)", "");
        Files.writeString(policyFile, driftedYaml, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(4_000_000L));

        // Cold restart against drifted YAML + existing SQLite rows must boot cleanly and quarantine only offending rows.
        ReloadingPolicyCatalogProvider restartedBase =
                ReloadingPolicyCatalogProvider.fromPath(policyFile, policyLoader, clock);
        CompositePolicyCatalogProvider restartedComposite = new CompositePolicyCatalogProvider(
                restartedBase, overrideRepo, new StateConfiguration().styleLibraryRepository(jdbi), policyLoader, JSON_MAPPER, clock);
        PolicyOverrideService restartedService = new PolicyOverrideService(
                restartedComposite, overrideRepo, policyLoader, jdbi, JSON_MAPPER, clock);
        PolicyResolver restartedResolver = new PolicyResolver(restartedComposite);

        List<QuarantineWarning> warnings = restartedService.quarantineWarnings();
        assertThat(warnings).hasSize(2);
        assertThat(warnings)
                .extracting(w -> w.scopeType() + ":" + w.scopeKey() + ":" + w.fieldPath())
                .containsExactlyInAnyOrder(
                        "primary_profile:friend:toolpack",
                        "chat:101:unknown_field");

        // Coupled valid overrides (friend min_delay=25m, max_delay=30m) and colleague override remain active!
        ResolvedPolicy friendResolved = restartedResolver.resolve(101L, List.of("friend"));
        assertThat(friendResolved.pickupCurve().minDelay()).isEqualTo(Duration.ofMinutes(25));
        assertThat(friendResolved.pickupCurve().maxDelay()).isEqualTo(Duration.ofMinutes(30));
        assertThat(friendResolved.toolpack()).isEqualTo("personal"); // fell back to friend's YAML baseline toolpack

        // Provenance flags the quarantined field while keeping unrelated writes possible, and fixing clears warning.
        ScopeProvenance friendProv = restartedService.inspectScope(ScopeType.PRIMARY_PROFILE, "friend");
        FieldProvenance toolpackProv = findField(friendProv.fields(), "toolpack");
        assertThat(toolpackProv.quarantined()).isTrue();
        assertThat(toolpackProv.quarantineReason()).contains("client");
        assertThat(toolpackProv.overridden()).isFalse();

        // Fixing the quarantined field un-quarantines it cleanly.
        restartedService.patchScope(
                ScopeType.PRIMARY_PROFILE,
                "friend",
                Map.of("toolpack", StringNode.valueOf("colleague")),
                "admin");
        restartedService.resetField(ScopeType.CHAT, "101", "unknown_field");
        assertThat(restartedService.quarantineWarnings()).isEmpty();
        assertThat(restartedResolver.resolve(101L, List.of("friend")).toolpack()).isEqualTo("colleague");
    }

    @Test
    void reportsAccurateProvenanceAcrossAllTiersAndExportsRoundTripYaml() {
        clock.advance(Duration.ofMinutes(1));
        overrideService.patchScope(
                ScopeType.DEFAULTS,
                "global",
                Map.of("style_sample_turns", IntNode.valueOf(14)),
                "admin");
        clock.advance(Duration.ofMinutes(1));
        overrideService.patchScope(
                ScopeType.PRIMARY_PROFILE,
                "friend",
                Map.of("model", StringNode.valueOf("openai/gpt-5")),
                "admin");
        clock.advance(Duration.ofMinutes(1));
        overrideService.patchScope(
                ScopeType.MODIFIER,
                "vip",
                Map.of("reasoning_effort", StringNode.valueOf("high")),
                "admin");
        clock.advance(Duration.ofMinutes(1));
        overrideService.patchScope(
                ScopeType.CHAT,
                "700",
                Map.of("mode", StringNode.valueOf("autonomous")),
                "mcp");

        ResolvedChatProvenance chat700 = overrideService.inspectResolvedChat(700L, List.of("friend", "vip"));
        assertThat(chat700.primaryProfile()).isEqualTo("friend");
        assertThat(chat700.appliedModifiers()).containsExactly("vip");

        FieldProvenance typingPatience = findField(chat700.fields(), "typing_patience");
        assertThat(typingPatience.sourceTier()).isEqualTo(SourceTier.DEFAULT);
        assertThat(typingPatience.overridden()).isFalse();
        assertThat(typingPatience.effectiveValue().asDouble()).isEqualTo(0.65);

        FieldProvenance styleTurns = findField(chat700.fields(), "style_sample_turns");
        assertThat(styleTurns.sourceTier()).isEqualTo(SourceTier.SQLITE_OVERRIDE);
        assertThat(styleTurns.overridden()).isTrue();
        assertThat(styleTurns.baselineValue().asInt()).isEqualTo(8);
        assertThat(styleTurns.effectiveValue().asInt()).isEqualTo(14);
        assertThat(styleTurns.updatedBy()).isEqualTo("admin");

        FieldProvenance toolpack = findField(chat700.fields(), "toolpack");
        assertThat(toolpack.sourceTier()).isEqualTo(SourceTier.PROFILE);
        assertThat(toolpack.overridden()).isFalse();

        FieldProvenance model = findField(chat700.fields(), "model");
        assertThat(model.sourceTier()).isEqualTo(SourceTier.SQLITE_OVERRIDE);
        assertThat(model.overridden()).isTrue();
        assertThat(model.baselineValue().asString()).isEqualTo("moonshotai/kimi-k3.1-pro");
        assertThat(model.effectiveValue().asString()).isEqualTo("openai/gpt-5");

        FieldProvenance effort = findField(chat700.fields(), "reasoning_effort");
        assertThat(effort.sourceTier()).isEqualTo(SourceTier.SQLITE_OVERRIDE);
        assertThat(effort.baselineValue().asString()).isEqualTo("medium"); // vip YAML baseline
        assertThat(effort.effectiveValue().asString()).isEqualTo("high");

        FieldProvenance sttModel = findField(chat700.fields(), "stt_model");
        assertThat(sttModel.sourceTier()).isEqualTo(SourceTier.YAML_CHAT_OVERRIDE);
        assertThat(sttModel.overridden()).isFalse();
        assertThat(sttModel.effectiveValue().asString()).isEqualTo("openai/whisper-large-v3");

        FieldProvenance mode = findField(chat700.fields(), "mode");
        assertThat(mode.sourceTier()).isEqualTo(SourceTier.SQLITE_OVERRIDE);
        assertThat(mode.overridden()).isTrue();
        assertThat(mode.baselineValue().asString()).isEqualTo("shadow_draft"); // YAML chat_overrides[700]
        assertThat(mode.effectiveValue().asString()).isEqualTo("autonomous");
        assertThat(mode.updatedBy()).isEqualTo("mcp");

        // Snapshot view includes all tiers, optional YAML scope descriptions, and toolpacks.
        PolicySnapshotView snapshotView = overrideService.inspectAll();
        assertThat(snapshotView.defaults().description()).isNull();
        assertThat(snapshotView.primaryProfiles().get("friend").description())
                .isNotBlank()
                .contains("personal");
        assertThat(snapshotView.modifiers().get("vip").description())
                .isNotBlank()
                .contains("24/7");
        assertThat(snapshotView.chatOverrides()).containsKey("700");
        assertThat(snapshotView.chatOverrides().get("700").description()).isNull();
        assertThat(snapshotView.toolpacks()).containsKeys("none", "personal", "colleague", "client");

        // Read-only YAML description metadata cannot be mutated through policy_overrides.
        assertThatThrownBy(() -> overrideService.patchScope(
                        ScopeType.PRIMARY_PROFILE,
                        "friend",
                        Map.of("description", StringNode.valueOf("Attempted override")),
                        "admin"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("description");

        // Exported effective YAML round-trips cleanly through PolicyLoader.loadYaml, preserving descriptions.
        String exportedYaml = overrideService.exportEffectiveYaml();
        PolicyCatalog roundTripped = policyLoader.loadYaml(exportedYaml);
        assertThat(roundTripped).isEqualTo(compositeProvider.current());
        assertThat(roundTripped.primaryProfiles().get("friend").description())
                .isEqualTo(snapshotView.primaryProfiles().get("friend").description());
        assertThat(roundTripped.modifiers().get("vip").description())
                .isEqualTo(snapshotView.modifiers().get("vip").description());
    }

    @Test
    void supportsThreeTierBehavioralFocusOverridesProvenanceValidationAndDriftQuarantine() throws Exception {
        // 1. Patch promoted focus.* fields across defaults, primary_profile, modifier, and chat.
        overrideService.patchScope(
                ScopeType.DEFAULTS,
                "global",
                Map.of("focus.half_life", StringNode.valueOf("180s")),
                "admin");
        overrideService.patchScope(
                ScopeType.PRIMARY_PROFILE,
                "friend",
                Map.of(
                        "focus.high_focus_mean_hold", StringNode.valueOf("150s"),
                        "focus.warm_min_delay", StringNode.valueOf("2s")),
                "admin");
        overrideService.patchScope(
                ScopeType.MODIFIER,
                "vip",
                Map.of("focus.peer_message_boost", DoubleNode.valueOf(0.35)),
                "admin");
        overrideService.patchScope(
                ScopeType.CHAT,
                "700",
                Map.of("focus.pickup_exponent", DoubleNode.valueOf(2.2)),
                "admin");

        // 2. Provenance across inspectScope, inspectAll, and inspectResolvedChat accurately reflects inheritance vs override.
        ScopeProvenance friendScope = overrideService.inspectScope(ScopeType.PRIMARY_PROFILE, "friend");
        FieldProvenance friendHalfLife = findField(friendScope.fields(), "focus.half_life");
        assertThat(friendHalfLife.effectiveValue().asString()).isEqualTo("3m");
        assertThat(friendHalfLife.baselineValue().asString()).isEqualTo("150s");
        assertThat(friendHalfLife.sourceTier()).isEqualTo(SourceTier.DEFAULT);
        assertThat(friendHalfLife.overridden()).isFalse();

        FieldProvenance friendHold = findField(friendScope.fields(), "focus.high_focus_mean_hold");
        assertThat(friendHold.effectiveValue().asString()).isEqualTo("150s");
        assertThat(friendHold.sourceTier()).isEqualTo(SourceTier.SQLITE_OVERRIDE);
        assertThat(friendHold.overridden()).isTrue();

        ResolvedChatProvenance chat700 = overrideService.inspectResolvedChat(700L, List.of("friend", "vip"));
        assertThat(findField(chat700.fields(), "focus.half_life").sourceTier()).isEqualTo(SourceTier.SQLITE_OVERRIDE);
        assertThat(findField(chat700.fields(), "focus.half_life").effectiveValue().asString()).isEqualTo("3m");
        assertThat(findField(chat700.fields(), "focus.high_focus_mean_hold").sourceTier())
                .isEqualTo(SourceTier.SQLITE_OVERRIDE);
        assertThat(findField(chat700.fields(), "focus.low_focus_mean_hold").sourceTier()).isEqualTo(SourceTier.DEFAULT);
        assertThat(findField(chat700.fields(), "focus.low_focus_mean_hold").overridden()).isFalse();
        assertThat(findField(chat700.fields(), "focus.peer_message_boost").effectiveValue().asDouble())
                .isEqualTo(0.35);
        assertThat(findField(chat700.fields(), "focus.pickup_exponent").effectiveValue().asDouble()).isEqualTo(2.2);

        PolicySnapshotView all = overrideService.inspectAll();
        assertThat(findField(all.primaryProfiles().get("colleague").fields(), "focus.half_life").sourceTier())
                .isEqualTo(SourceTier.DEFAULT);

        // 3. Reject invalid writes BEFORE committing and reject focus.* via MCP allowlist.
        long countBeforeInvalid = overrideRepo.countAll();
        assertThatThrownBy(() -> overrideService.patchScope(
                        ScopeType.PRIMARY_PROFILE,
                        "friend",
                        Map.of("focus.high_focus_mean_hold", StringNode.valueOf("300s")),
                        "admin"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_hold");
        assertThatThrownBy(() -> overrideService.patchScope(
                        ScopeType.CHAT,
                        "700",
                        Map.of("focus.warm_min_delay", StringNode.valueOf("10s")),
                        "admin"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("warm_max_delay");
        assertThatThrownBy(() -> overrideService.patchAndClearAllowlistedChatScope(
                        700L,
                        Map.of("focus.half_life", StringNode.valueOf("60s")),
                        Set.of(),
                        PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS,
                        "mcp"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("not writable");
        assertThat(overrideRepo.countAll()).isEqualTo(countBeforeInvalid);

        // 4. Round-trip effective YAML preserves sparse 3-tier focus overrides.
        String exportedYaml = overrideService.exportEffectiveYaml();
        assertThat(policyLoader.loadYaml(exportedYaml)).isEqualTo(compositeProvider.current());

        // 5. Upstream YAML drift reducing defaults.focus.max_hold below friend's SQLite high_focus_mean_hold
        // quarantines only friend:focus.high_focus_mean_hold while keeping all other overrides intact.
        String driftedYaml = Files.readString(policyFile, StandardCharsets.UTF_8)
                .replace("max_hold: 240s", "max_hold: 100s");
        Files.writeString(policyFile, driftedYaml, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(5_000_000L));

        ReloadingPolicyCatalogProvider restartedBase =
                ReloadingPolicyCatalogProvider.fromPath(policyFile, policyLoader, clock);
        CompositePolicyCatalogProvider restartedComposite = new CompositePolicyCatalogProvider(
                restartedBase, overrideRepo, new StateConfiguration().styleLibraryRepository(jdbi), policyLoader, JSON_MAPPER, clock);
        PolicyOverrideService restartedService = new PolicyOverrideService(
                restartedComposite, overrideRepo, policyLoader, jdbi, JSON_MAPPER, clock);

        assertThat(restartedService.quarantineWarnings())
                .extracting(w -> w.scopeType() + ":" + w.scopeKey() + ":" + w.fieldPath())
                .containsExactly("primary_profile:friend:focus.high_focus_mean_hold");

        ResolvedPolicy afterDrift = new PolicyResolver(restartedComposite).resolve(700L, List.of("friend", "vip"));
        assertThat(afterDrift.focus().highFocusMeanHold()).isEqualTo(Duration.ofSeconds(75));
        assertThat(afterDrift.focus().halfLife()).isEqualTo(Duration.ofMinutes(3));
        assertThat(afterDrift.focus().peerMessageBoost()).isEqualTo(0.35);
        assertThat(afterDrift.focus().pickupExponent()).isEqualTo(2.2);

        // Resetting the quarantined field clears warnings cleanly.
        restartedService.resetField(ScopeType.PRIMARY_PROFILE, "friend", "focus.high_focus_mean_hold");
        assertThat(restartedService.quarantineWarnings()).isEmpty();
    }

    @Test
    void layersTakeoverCooldownOverridesWithProvenanceExportAndQuarantine() {
        overrideService.patchScope(
                ScopeType.DEFAULTS,
                "global",
                Map.of("takeover_cooldown.draft", StringNode.valueOf("4m")),
                "admin");
        overrideService.patchScope(
                ScopeType.PRIMARY_PROFILE,
                "friend",
                Map.of("takeover_cooldown.read_receipt", StringNode.valueOf("90s")),
                "admin");
        overrideService.patchScope(
                ScopeType.CHAT,
                "700",
                Map.of("takeover_cooldown.outgoing_message", StringNode.valueOf("0s")),
                "admin");

        ResolvedPolicy chat700 = resolver.resolve(700L, List.of("friend"));
        assertThat(chat700.takeoverCooldownFor("outgoing_message")).isEqualTo(Duration.ZERO);
        assertThat(chat700.takeoverCooldownFor("read_receipt")).isEqualTo(Duration.ofSeconds(90));
        assertThat(chat700.takeoverCooldownFor("draft")).isEqualTo(Duration.ofMinutes(4));

        ResolvedChatProvenance resolvedProv = overrideService.inspectResolvedChat(700L, List.of("friend"));
        assertThat(findField(resolvedProv.fields(), "takeover_cooldown.outgoing_message").sourceTier())
                .isEqualTo(SourceTier.SQLITE_OVERRIDE);
        assertThat(findField(resolvedProv.fields(), "takeover_cooldown.outgoing_message").effectiveValue().asString())
                .isEqualTo("0s");
        assertThat(findField(resolvedProv.fields(), "takeover_cooldown.read_receipt").sourceTier())
                .isEqualTo(SourceTier.SQLITE_OVERRIDE);
        assertThat(findField(resolvedProv.fields(), "takeover_cooldown.draft").sourceTier())
                .isEqualTo(SourceTier.SQLITE_OVERRIDE);

        PolicySnapshotView snapshot = overrideService.inspectAll();
        ScopeProvenance friendProv = snapshot.primaryProfiles().get("friend");
        assertThat(findField(friendProv.fields(), "takeover_cooldown.draft").effectiveValue().asString())
                .isEqualTo("4m");
        assertThat(findField(friendProv.fields(), "takeover_cooldown.draft").sourceTier())
                .isEqualTo(SourceTier.DEFAULT);
        assertThat(findField(friendProv.fields(), "takeover_cooldown.read_receipt").sourceTier())
                .isEqualTo(SourceTier.SQLITE_OVERRIDE);

        String exportedYaml = compositeProvider.exportEffectiveYaml();
        PolicyCatalog exported = policyLoader.loadYaml(exportedYaml);
        assertThat(exported.defaults().takeoverCooldown().draft()).isEqualTo(Duration.ofMinutes(4));
        assertThat(exported.primaryProfiles().get("friend").takeoverCooldown().readReceipt())
                .isEqualTo(Duration.ofSeconds(90));
        assertThat(exported.chatOverrides().get(700L).takeoverCooldown().outgoingMessage())
                .isEqualTo(Duration.ZERO);

        // Quarantines malformed SQLite takeover_cooldown row cleanly on startup composition.
        overrideRepo.upsert(new PolicyOverride(
                "chat",
                "700",
                "takeover_cooldown.draft",
                "\"-5s\"",
                clock.instant(),
                "legacy"));
        CompositePolicyCatalogProvider quarantinedProvider = new CompositePolicyCatalogProvider(
                reloadingProvider, overrideRepo, new StateConfiguration().styleLibraryRepository(jdbi), policyLoader, JSON_MAPPER, clock);
        assertThat(quarantinedProvider.quarantineWarnings())
                .extracting(w -> w.scopeType() + ":" + w.scopeKey() + ":" + w.fieldPath())
                .containsExactly("chat:700:takeover_cooldown.draft");
        ResolvedPolicy afterQuarantine = new PolicyResolver(quarantinedProvider).resolve(700L, List.of("friend"));
        assertThat(afterQuarantine.takeoverCooldownFor("draft")).isEqualTo(Duration.ofMinutes(4));
    }

    @Test
    void overridesAndResetsStyleCuratorInstructionsInDefaultsScope() {
        String baselineInstructions = compositeProvider.current().defaults().styleCurator().instructions();
        assertThat(baselineInstructions).isNotBlank();

        String customPrompt = "Prefer multi-bubble comedic timing.\nNever echo raw percentages.";
        overrideService.patchScope(
                ScopeType.DEFAULTS,
                "global",
                Map.of(
                        "style_curator.instructions",
                        JSON_MAPPER.valueToTree(customPrompt)),
                "admin");

        assertThat(compositeProvider.current().defaults().styleCurator().instructions())
                .isEqualTo(customPrompt);

        String exportedYaml = compositeProvider.exportEffectiveYaml();
        PolicyCatalog exported = policyLoader.loadYaml(exportedYaml);
        assertThat(exported.defaults().styleCurator().instructions())
                .isEqualTo(customPrompt);

        ScopeProvenance defaultsProv = overrideService.inspectAll().defaults();
        FieldProvenance instrProv = findField(defaultsProv.fields(), "style_curator.instructions");
        assertThat(instrProv.overridden()).isTrue();
        assertThat(instrProv.sourceTier()).isEqualTo(SourceTier.SQLITE_OVERRIDE);

        overrideService.resetField(ScopeType.DEFAULTS, "global", "style_curator.instructions");
        assertThat(compositeProvider.current().defaults().styleCurator().instructions())
                .isEqualTo(baselineInstructions);
    }

    @Test
    void overridesValidatesAndResetsBurstSettleMediaGraceInDefaultsScope() {
        Duration baselineMediaGrace = compositeProvider.current().defaults().burstSettle().mediaGrace();
        assertThat(baselineMediaGrace).isEqualTo(Duration.ofMillis(2500));

        overrideService.patchScope(
                ScopeType.DEFAULTS,
                "global",
                Map.of("burst_settle.media_grace", StringNode.valueOf("4s")),
                "admin");

        assertThat(compositeProvider.current().defaults().burstSettle().mediaGrace())
                .isEqualTo(Duration.ofSeconds(4));

        String exportedYaml = compositeProvider.exportEffectiveYaml();
        PolicyCatalog exported = policyLoader.loadYaml(exportedYaml);
        assertThat(exported.defaults().burstSettle().mediaGrace())
                .isEqualTo(Duration.ofSeconds(4));

        ScopeProvenance defaultsProv = overrideService.inspectAll().defaults();
        FieldProvenance graceProv = findField(defaultsProv.fields(), "burst_settle.media_grace");
        assertThat(graceProv.overridden()).isTrue();
        assertThat(graceProv.sourceTier()).isEqualTo(SourceTier.SQLITE_OVERRIDE);

        // Zero duration disables extra media grace cleanly.
        overrideService.patchScope(
                ScopeType.DEFAULTS,
                "global",
                Map.of("burst_settle.media_grace", StringNode.valueOf("0s")),
                "admin");
        assertThat(compositeProvider.current().defaults().burstSettle().mediaGrace())
                .isEqualTo(Duration.ZERO);

        // Reject negative duration before committing.
        assertThatThrownBy(() -> overrideService.patchScope(
                        ScopeType.DEFAULTS,
                        "global",
                        Map.of("burst_settle.media_grace", StringNode.valueOf("-500ms")),
                        "admin"))
                .isInstanceOf(PolicyValidationException.class);
        assertThat(compositeProvider.current().defaults().burstSettle().mediaGrace())
                .isEqualTo(Duration.ZERO);

        overrideService.resetField(ScopeType.DEFAULTS, "global", "burst_settle.media_grace");
        assertThat(compositeProvider.current().defaults().burstSettle().mediaGrace())
                .isEqualTo(baselineMediaGrace);
    }

    @Test
    void enforcesWriteValidationAndNearestParentQuarantineForStyleProfileLibraryReferences() throws Exception {
        // 1. Write validation fails closed when patching an unknown library:<slug>.
        assertThatThrownBy(() -> overrideService.patchScope(
                        ScopeType.CHAT, "101", Map.of("style_profile", StringNode.valueOf("library:missing")), "admin"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("Unknown style library profile");

        // 2. Nearest-parent quarantine on non-defaults overrides:
        // defaults -> library:general (valid), friend -> curator (valid), chat 701 -> library:deleted (missing).
        // Quarantining chat:701 must fall back to friend (curator), never skipping past friend to defaults!
        var styleLibraryRepo = new StateConfiguration().styleLibraryRepository(jdbi);
        Instant t0 = clock.instant();
        styleLibraryRepo.insert(new com.impatient0.envoy.state.StyleLibraryProfile(
                "general", "General", "", "{\"pragmatic_notes\":[],\"excerpts\":[]}",
                null, null, null, null, t0, t0));
        overrideRepo.upsert(new PolicyOverride(
                "defaults", "global", "style_profile", "\"library:general\"", t0, "admin"));
        overrideRepo.upsert(new PolicyOverride(
                "primary_profile", "friend", "style_profile", "\"curator\"", t0, "admin"));
        overrideRepo.upsert(new PolicyOverride(
                "chat", "701", "style_profile", "\"library:deleted\"", t0, "admin"));
        compositeProvider.recompose();

        assertThat(compositeProvider.quarantineWarnings())
                .extracting(w -> w.scopeType() + ":" + w.scopeKey() + ":" + w.fieldPath())
                .containsExactly("chat:701:style_profile");
        assertThat(resolver.resolve(701L, List.of("friend")).styleProfile()).isEqualTo("curator");
        assertThat(resolver.resolve(702L, List.of("client")).styleProfile()).isEqualTo("library:general");

        // 3. Invalid library:<slug> on top-level defaults (SQLite override) forces effective defaults.style_profile to "off"
        // instead of reverting to baseline YAML "curator".
        overrideRepo.deleteScope("chat", "701");
        overrideRepo.deleteScope("primary_profile", "friend");
        overrideRepo.upsert(new PolicyOverride(
                "defaults", "global", "style_profile", "\"library:missing-default\"", t0, "admin"));
        compositeProvider.recompose();

        assertThat(compositeProvider.quarantineWarnings())
                .extracting(w -> w.scopeType() + ":" + w.scopeKey() + ":" + w.fieldPath())
                .containsExactly("defaults:global:style_profile");
        assertThat(compositeProvider.current().defaults().styleProfile()).isEqualTo("off");
        assertThat(resolver.resolve(701L, List.of("friend")).styleProfile()).isEqualTo("off");

        // 4. Invalid library:<slug> in baseline YAML on defaults and non-defaults scopes boots safely with QuarantineWarnings.
        overrideRepo.deleteScope("defaults", "global");
        String yamlMissingBoth = Files.readString(policyFile, StandardCharsets.UTF_8)
                .replace("  style_profile: curator", "  style_profile: library:missing-yaml-default")
                .replace("  friend:\n", "  friend:\n    style_profile: library:missing-yaml-friend\n");
        Files.writeString(policyFile, yamlMissingBoth, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(6_000_000L));

        ReloadingPolicyCatalogProvider yamlBrokenBase =
                ReloadingPolicyCatalogProvider.fromPath(policyFile, policyLoader, clock);
        CompositePolicyCatalogProvider yamlBrokenProvider = new CompositePolicyCatalogProvider(
                yamlBrokenBase, overrideRepo, styleLibraryRepo, policyLoader, JSON_MAPPER, clock);
        assertThat(yamlBrokenProvider.quarantineWarnings())
                .extracting(w -> w.scopeType() + ":" + w.scopeKey() + ":" + w.fieldPath())
                .containsExactlyInAnyOrder(
                        "defaults:global:style_profile",
                        "primary_profile:friend:style_profile");
        PolicyResolver yamlBrokenResolver = new PolicyResolver(yamlBrokenProvider);
        assertThat(yamlBrokenProvider.current().defaults().styleProfile()).isEqualTo("off");
        assertThat(yamlBrokenResolver.resolve(701L, List.of("friend")).styleProfile()).isEqualTo("off");
        // Verify provenance reports friend as inherited (DEFAULT) when its YAML style_profile was quarantined.
        PolicyOverrideService yamlBrokenSvc = new PolicyOverrideService(
                yamlBrokenProvider, overrideRepo, policyLoader, jdbi, JSON_MAPPER, clock);
        FieldProvenance friendStyleProv = findField(
                yamlBrokenSvc.inspectScope(ScopeType.PRIMARY_PROFILE, "friend").fields(),
                "style_profile");
        assertThat(friendStyleProv.quarantined()).isTrue();
        assertThat(friendStyleProv.effectiveValue().asString()).isEqualTo("off");
        assertThat(friendStyleProv.sourceTier()).isEqualTo(SourceTier.DEFAULT);
    }

    private static FieldProvenance findField(List<FieldProvenance> fields, String path) {
        return fields.stream()
                .filter(f -> f.fieldPath().equals(path))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing field provenance: " + path));
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration duration) {
            current.updateAndGet(t -> t.plus(duration));
        }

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
            return current.get();
        }
    }
}
