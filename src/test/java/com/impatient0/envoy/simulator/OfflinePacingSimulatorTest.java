package com.impatient0.envoy.simulator;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.Filter;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceDataset;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.OnlineInterval;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.SimulationConfig;
import com.impatient0.envoy.simulator.SimulationReport.ProfileMetrics;
import com.impatient0.envoy.simulator.SimulationReport.QuantileStats;
import com.impatient0.envoy.simulator.SimulationReport.ScenarioResult;
import com.impatient0.envoy.testsupport.SimulatorFixtures;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class OfflinePacingSimulatorTest {

    private static final Path DEFAULT_POLICIES = Path.of("config/policies.yaml");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void loadsTgCadenceV12SchemaStrictlyReadOnlyAndAppliesEnvoyOverlayAndFilters() throws Exception {
        Path dbPath = tempDir.resolve("messages.db");
        Path envoyDbPath = tempDir.resolve("envoy.db");
        createTgCadenceV12Db(dbPath);
        createEnvoyDb(envoyDbPath);

        long t0 = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond(); // 14:00 +03:00
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 101L, "Alice");
            insertContact(conn, 102L, "Bob");
            insertContact(conn, 103L, "Ignored");

            insertMessage(conn, 101L, 1L, 0, "peer", "hey!", t0, null);
            insertMessage(conn, 101L, 2L, 0, "peer", "deleted msg", t0 + 5, t0 + 6);
            insertMessage(conn, 101L, 3L, 1, "human", "yo", t0 + 25, null);
            insertMessage(conn, 102L, 1L, 0, "peer", "status update?", t0 + 100, null);
            insertMessage(conn, 103L, 1L, 0, "peer", "should be ignored", t0 + 10, null);
        }
        try (Connection envoyConn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath())) {
            insertChatSettings(envoyConn, 101L, "[\"friend\"]", null);
            insertChatSettings(envoyConn, 102L, "[\"client\"]", "autonomous");
            insertChatSettings(envoyConn, 103L, "[\"friend\"]", "ignore");
        }

        byte[] beforeMessagesHash = sha256(dbPath);
        byte[] beforeEnvoyHash = sha256(envoyDbPath);
        assertThat(dbPath.toFile().setReadOnly()).isTrue();
        assertThat(envoyDbPath.toFile().setReadOnly()).isTrue();

        try {
            MessagesDbTraceReader reader = new MessagesDbTraceReader(JSON_MAPPER);
            TraceDataset all = reader.load(dbPath, envoyDbPath, Filter.none());
            assertThat(all.contacts()).hasSize(3);
            assertThat(all.contacts()).extracting(MessagesDbTraceReader.ContactTrace::chatId)
                    .containsExactly(101L, 102L, 103L);
            assertThat(all.contacts().get(1).modeOverride()).isEqualTo(PolicyMode.AUTONOMOUS);
            assertThat(all.contacts().get(2).modeOverride()).isEqualTo(PolicyMode.IGNORE);
            assertThat(all.totalMessages()).isEqualTo(4);

            TraceDataset byTag = reader.load(dbPath, envoyDbPath, new Filter(Set.of(), "client"));
            assertThat(byTag.contacts()).hasSize(1);
            assertThat(byTag.contacts().getFirst().chatId()).isEqualTo(102L);

            TraceDataset byChat = reader.load(dbPath, envoyDbPath, new Filter(Set.of(101L), null));
            assertThat(byChat.contacts()).hasSize(1);
            assertThat(byChat.contacts().getFirst().messages()).hasSize(2);

            // Without envoy.db, --tag applies as the simulation profile tag for raw v1.2 calibration.
            TraceDataset rawWithTag = reader.load(dbPath, null, new Filter(Set.of(101L), "friend"));
            assertThat(rawWithTag.contacts()).hasSize(1);
            assertThat(rawWithTag.contacts().getFirst().tags()).containsExactly("friend");
            assertThat(rawWithTag.contacts().getFirst().modeOverride()).isNull();
        } finally {
            dbPath.toFile().setWritable(true);
            envoyDbPath.toFile().setWritable(true);
        }

        assertThat(sha256(dbPath)).isEqualTo(beforeMessagesHash);
        assertThat(sha256(envoyDbPath)).isEqualTo(beforeEnvoyHash);
        assertThat(Files.exists(tempDir.resolve("messages.db-wal"))).isFalse();
        assertThat(Files.exists(tempDir.resolve("messages.db-shm"))).isFalse();
        assertThat(Files.exists(tempDir.resolve("envoy.db-wal"))).isFalse();
        assertThat(Files.exists(tempDir.resolve("envoy.db-shm"))).isFalse();
    }

    @Test
    void reproducesByteIdenticalReportsAndValidatesQuantilesAndBaselines() throws Exception {
        Path dbPath = tempDir.resolve("replay.db");
        Path envoyDbPath = tempDir.resolve("replay-envoy.db");
        createTgCadenceV12Db(dbPath);
        createEnvoyDb(envoyDbPath);

        long dayBase = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond(); // 14:00 +03:00
        long quietNight = Instant.parse("2026-12-01T23:00:00Z").getEpochSecond(); // 02:00 +03:00 (quiet hours)

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 201L, "FriendOne");
            insertContact(conn, 202L, "ClientOne");
            insertContact(conn, 203L, "ShadowPausedFriend");

            // Friend: multi-bubble burst (1s apart -> settles as 1 burst) + authentic human reply (15s after last bubble)
            insertMessage(conn, 201L, 1L, 0, "peer", "hey", dayBase, null);
            insertMessage(conn, 201L, 2L, 0, "peer", "you free later?", dayBase + 1, null);
            insertMessage(conn, 201L, 3L, 1, "human", "yeah what's up?", dayBase + 16, null);

            // Friend: second turn + pre-daemon unknown outgoing reply (50s)
            insertMessage(conn, 201L, 4L, 0, "peer", "coffee at 6?", dayBase + 900, null);
            insertMessage(conn, 201L, 5L, 1, "unknown", "sounds good!", dayBase + 950, null);

            // Friend: peer message answered ONLY by daemon -> must be excluded from human baseline
            insertMessage(conn, 201L, 6L, 0, "peer", "on my way", dayBase + 2000, null);
            insertMessage(conn, 201L, 7L, 1, "daemon", "cool see you", dayBase + 2015, null);

            // Client: daytime cold start + human reply (40s)
            insertMessage(conn, 202L, 1L, 0, "peer", "please review the attached scope", dayBase + 300, null);
            insertMessage(conn, 202L, 2L, 1, "human", "will check today", dayBase + 340, null);

            // Client: quiet-hours message (02:00 +03:00 -> clamped to ~09:00 +03:00) + >24h human reply (excluded from baseline)
            insertMessage(conn, 202L, 3L, 0, "peer", "urgent overnight question", quietNight, null);
            insertMessage(conn, 202L, 4L, 1, "human", "following up next week", quietNight + 100_000L, null);

            // Shadow override contact must NOT be simulated even with friend tag
            insertMessage(conn, 203L, 1L, 0, "peer", "ping shadow", dayBase + 400, null);
        }
        try (Connection envoyConn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath())) {
            insertChatSettings(envoyConn, 201L, "[\"friend\"]", null);
            insertChatSettings(envoyConn, 202L, "[\"client\"]", null);
            insertChatSettings(envoyConn, 203L, "[\"friend\"]", "shadow_draft");
        }

        PolicyCatalog catalog = new PolicyLoader().load(DEFAULT_POLICIES);
        TraceDataset dataset = new MessagesDbTraceReader(JSON_MAPPER).load(dbPath, envoyDbPath, Filter.none());
        OfflinePacingSimulator simulator = new OfflinePacingSimulator();
        SimulationConfig config = SimulatorFixtures.simulationConfig(
                3.0, 42L, ZoneId.of("+03:00"), null, OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC);

        SimulationReport first = simulator.simulate(dataset, catalog, config, dbPath.toString(), DEFAULT_POLICIES.toString());
        SimulationReport second = simulator.simulate(dataset, catalog, config, dbPath.toString(), DEFAULT_POLICIES.toString());

        assertThat(first.formatText()).isEqualTo(second.formatText());
        assertThat(first.formatJson(JSON_MAPPER)).isEqualTo(second.formatJson(JSON_MAPPER));

        // Authentic human baseline includes only 15s, 50s, 40s (excludes daemon=15s and >24h=100_000s)
        QuantileStats human = first.humanBaselineReplySec();
        assertThat(human.count()).isEqualTo(3);
        assertThat(human.p10()).isLessThanOrEqualTo(human.p50());
        assertThat(human.p50()).isLessThanOrEqualTo(human.p90());
        assertThat(human.p50()).isEqualTo(40.0);

        ScenarioResult baseline = first.scenarios().getFirst();
        // 3 friend turns (burst [1,2] coalesced to 1 turn + turn 4 + turn 6) + 2 client turns = 5 simulated turns
        assertThat(baseline.simulatedTurns()).isEqualTo(5);
        assertThat(baseline.onlineDutyCycle()).isGreaterThan(0.0).isLessThanOrEqualTo(1.0);

        assertQuantileOrdering(baseline.burstSettleLatencySec());
        assertQuantileOrdering(baseline.timeToReadSec());
        assertQuantileOrdering(baseline.timeToFirstReplySec());
        assertQuantileOrdering(baseline.inChatDwellSec());

        // Quiet-hours turn on client clamps until morning (~7h) -> p90 reply latency > 3600s
        assertThat(baseline.timeToFirstReplySec().p90()).isGreaterThan(3600.0);

        // Uniform in-chat-only pre-LLM read: both Friend and Client cold wakes leave messages unread through LLM inference
        ProfileMetrics friendMetrics = findProfile(baseline, "friend");
        ProfileMetrics clientMetrics = findProfile(baseline, "client");
        assertThat(friendMetrics.timeToReadSec().p50()).isPositive();
        assertThat(clientMetrics.timeToReadSec().p50()).isPositive();
    }

    @Test
    void uniformInChatOnlyPreLlmReadGivesColdWakesParityAcrossProfilesWhileInChatReadsAtTurnStart() throws Exception {
        Path policyPath = tempDir.resolve("equal-pickup-policies.yaml");
        String yaml = Files.readString(DEFAULT_POLICIES, StandardCharsets.UTF_8)
                .replaceFirst("(?ms)(friend:.*?pickup_curve:\\s*min_delay:\\s*)\\S+(\\s*max_delay:\\s*)\\S+", "$110s$210s")
                .replaceFirst("(?ms)(client:.*?pickup_curve:\\s*min_delay:\\s*)\\S+(\\s*max_delay:\\s*)\\S+", "$110s$210s");
        Files.writeString(policyPath, yaml, StandardCharsets.UTF_8);
        PolicyCatalog catalog = new PolicyLoader().load(policyPath);

        Path dbPath = tempDir.resolve("early-read.db");
        Path envoyDbPath = tempDir.resolve("early-read-envoy.db");
        createTgCadenceV12Db(dbPath);
        createEnvoyDb(envoyDbPath);
        long dayBase = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond(); // 14:00 +03:00 (inside both windows)

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 301L, "Friend");
            insertContact(conn, 302L, "Client");

            insertMessage(conn, 301L, 1L, 0, "peer", "quick question about tonight?", dayBase, null);
            insertMessage(conn, 302L, 1L, 0, "peer", "quick question about tonight?", dayBase + 7200, null);
        }
        try (Connection envoyConn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath())) {
            insertChatSettings(envoyConn, 301L, "[\"friend\"]", null);
            insertChatSettings(envoyConn, 302L, "[\"client\"]", null);
        }

        TraceDataset dataset = new MessagesDbTraceReader(JSON_MAPPER).load(dbPath, envoyDbPath, Filter.none());
        SimulationConfig config = SimulatorFixtures.simulationConfig(
                3.0, 42L, ZoneId.of("+03:00"), null, OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC);
        SimulationTrace trace = new OfflinePacingSimulator()
                .simulateWithTrace(dataset, catalog, config, dbPath.toString(), policyPath.toString())
                .trace();

        SimulationTrace.TurnTrace friendTurn = findChat(trace.scenarios().getFirst().chats(), 301L).turns().getFirst();
        SimulationTrace.TurnTrace clientTurn = findChat(trace.scenarios().getFirst().chats(), 302L).turns().getFirst();
        // Both cold wakes leave messages unread through LLM inference: readAt == llmDoneAt and earlyRead == false
        assertThat(friendTurn.earlyRead()).isFalse();
        assertThat(clientTurn.earlyRead()).isFalse();
        assertThat(friendTurn.readAtMs()).isEqualTo(friendTurn.llmDoneAtMs());
        assertThat(clientTurn.readAtMs()).isEqualTo(clientTurn.llmDoneAtMs());
        assertThat(friendTurn.typingStartAtMs() - friendTurn.llmDoneAtMs()).isGreaterThanOrEqualTo(1000L);
        assertThat(clientTurn.typingStartAtMs() - clientTurn.llmDoneAtMs()).isGreaterThanOrEqualTo(1000L);
    }

    @Test
    void mergesOverlappingOnlineIntervalsWithoutDoubleCounting() {
        List<OnlineInterval> overlapping = List.of(
                new OnlineInterval(10_000L, 40_000L),
                new OnlineInterval(20_000L, 60_000L),
                new OnlineInterval(80_000L, 100_000L));
        // Merged: [10s, 60s] (50s) + [80s, 100s] (20s) = 70s over 100s span -> 0.70
        double duty = OfflinePacingSimulator.computeMergedDutyCycle(overlapping, 0L, 100_000L);
        assertThat(duty).isEqualTo(0.70);
    }

    @Test
    void cliSupportsSweepTextAndJsonFormatsAndRejectsInvalidArguments() throws Exception {
        Path dbPath = tempDir.resolve("cli.db");
        createTgCadenceV12Db(dbPath);
        long dayBase = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond();

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 401L, "Friend");
            insertMessage(conn, 401L, 1L, 0, "peer", "hey", dayBase, null);
            insertMessage(conn, 401L, 2L, 1, "human", "hi!", dayBase + 20, null);
            insertMessage(conn, 401L, 3L, 0, "peer", "free tomorrow?", dayBase + 1200, null);
            insertMessage(conn, 401L, 4L, 1, "human", "yup", dayBase + 1230, null);
        }

        // Sweep in text mode (raw v1.2 messages.db calibrated directly via --tag friend)
        ByteArrayOutputStream textOut = new ByteArrayOutputStream();
        ByteArrayOutputStream textErr = new ByteArrayOutputStream();
        int textCode = PacingSimulatorCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--tag", "friend",
                    "--policies", DEFAULT_POLICIES.toString(),
                    "--timezone", "+03:00",
                    "--seed", "42",
                    "--llm-latency-sec", "3.0",
                    "--sweep",
                    "--format", "text"
                },
                new PrintStream(textOut, true, StandardCharsets.UTF_8),
                new PrintStream(textErr, true, StandardCharsets.UTF_8));
        assertThat(textCode).isZero();
        assertThat(textErr.toString(StandardCharsets.UTF_8)).isEmpty();
        String textReport = textOut.toString(StandardCharsets.UTF_8);
        assertThat(textReport)
                .contains("Sim [baseline]")
                .contains("Sim [dwell=low]")
                .contains("Sim [dwell=normal]")
                .contains("Sim [dwell=high]")
                .contains("Human (origin=human)")
                .contains("Online duty cycle (%)");

        // Sweep in JSON mode
        ByteArrayOutputStream jsonOut = new ByteArrayOutputStream();
        ByteArrayOutputStream jsonErr = new ByteArrayOutputStream();
        int jsonCode = PacingSimulatorCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--tag", "friend",
                    "--sweep",
                    "--format", "json"
                },
                new PrintStream(jsonOut, true, StandardCharsets.UTF_8),
                new PrintStream(jsonErr, true, StandardCharsets.UTF_8));
        assertThat(jsonCode).isZero();
        JsonNode root = JSON_MAPPER.readTree(jsonOut.toString(StandardCharsets.UTF_8));
        assertThat(root.path("scenarios")).hasSize(4);
        assertThat(root.path("scenarios").get(0).path("label").asString()).isEqualTo("baseline");
        assertThat(root.path("scenarios").get(1).path("label").asString()).isEqualTo("dwell=low");
        assertThat(root.path("scenarios").get(3).path("label").asString()).isEqualTo("dwell=high");
        double lowDwellP50 = root.path("scenarios").get(1).path("in_chat_dwell_sec").path("p50").asDouble();
        double highDwellP50 = root.path("scenarios").get(3).path("in_chat_dwell_sec").path("p50").asDouble();
        assertThat(lowDwellP50).isLessThan(highDwellP50);

        // Single-chat & dwell-override filter run
        ByteArrayOutputStream filteredOut = new ByteArrayOutputStream();
        ByteArrayOutputStream filteredErr = new ByteArrayOutputStream();
        int filteredCode = PacingSimulatorCli.run(
                new String[] {
                    "--db=" + dbPath,
                    "--chat-id", "401",
                    "--tag", "friend",
                    "--dwell-override", "high",
                    "--format", "json"
                },
                new PrintStream(filteredOut, true, StandardCharsets.UTF_8),
                new PrintStream(filteredErr, true, StandardCharsets.UTF_8));
        assertThat(filteredCode).isZero();
        JsonNode filteredRoot = JSON_MAPPER.readTree(filteredOut.toString(StandardCharsets.UTF_8));
        assertThat(filteredRoot.path("contacts_simulated").asInt()).isEqualTo(1);
        assertThat(filteredRoot.path("scenarios")).hasSize(1);
        assertThat(filteredRoot.path("scenarios").get(0).path("label").asString()).isEqualTo("dwell=high");

        // Help returns 0
        ByteArrayOutputStream helpOut = new ByteArrayOutputStream();
        ByteArrayOutputStream helpErr = new ByteArrayOutputStream();
        assertThat(PacingSimulatorCli.run(
                new String[] {"--help"},
                new PrintStream(helpOut, true, StandardCharsets.UTF_8),
                new PrintStream(helpErr, true, StandardCharsets.UTF_8))).isZero();
        assertThat(helpOut.toString(StandardCharsets.UTF_8)).contains("Usage: PacingSimulatorCli");

        // Invalid args -> non-zero exit + clean usage on stderr
        ByteArrayOutputStream badOut = new ByteArrayOutputStream();
        ByteArrayOutputStream badErr = new ByteArrayOutputStream();
        int badCode = PacingSimulatorCli.run(
                new String[] {"--format", "xml"},
                new PrintStream(badOut, true, StandardCharsets.UTF_8),
                new PrintStream(badErr, true, StandardCharsets.UTF_8));
        assertThat(badCode).isNotZero();
        assertThat(badErr.toString(StandardCharsets.UTF_8)).contains("Usage: PacingSimulatorCli");

        // Blank --trace-out -> non-zero exit
        ByteArrayOutputStream badTraceOut = new ByteArrayOutputStream();
        ByteArrayOutputStream badTraceErr = new ByteArrayOutputStream();
        int badTraceCode = PacingSimulatorCli.run(
                new String[] {"--db", dbPath.toString(), "--trace-out", "   "},
                new PrintStream(badTraceOut, true, StandardCharsets.UTF_8),
                new PrintStream(badTraceErr, true, StandardCharsets.UTF_8));
        assertThat(badTraceCode).isEqualTo(2);
    }

    @Test
    void exportsDeterministicPrivacySafeTraceJsonWithoutPerturbingReport() throws Exception {
        Path dbPath = tempDir.resolve("trace-export.db");
        createTgCadenceV12Db(dbPath);
        long dayBase = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond(); // 14:00 +03:00
        long quietNight = Instant.parse("2026-12-01T23:00:00Z").getEpochSecond(); // 02:00 +03:00

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 501L, "FriendTrace");
            insertMessage(conn, 501L, 1L, 0, "peer", "SECRET_PEER_BODY_1", dayBase, null);
            insertMessage(conn, 501L, 2L, 1, "human", "SECRET_HUMAN_REPLY_1?", dayBase + 18, null);
            insertMessage(conn, 501L, 3L, 0, "peer", "SECRET_PEER_QUIET_2", quietNight, null);
            insertMessage(conn, 501L, 4L, 1, "daemon", "SECRET_DAEMON_REPLY", quietNight + 30, null);
        }

        PolicyCatalog catalog = new PolicyLoader().load(DEFAULT_POLICIES);
        TraceDataset dataset = new MessagesDbTraceReader(JSON_MAPPER).load(dbPath, null, new Filter(Set.of(), "friend"));
        SimulationConfig config = SimulatorFixtures.simulationConfig(
                3.0, 42L, ZoneId.of("+03:00"), null, OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC);
        OfflinePacingSimulator simulator = new OfflinePacingSimulator();

        SimulationReport reportOnly = simulator.simulateSweep(dataset, catalog, config, dbPath.toString(), "policies.yaml");
        OfflinePacingSimulator.SimulationOutcome outcome1 =
                simulator.simulateSweepWithTrace(dataset, catalog, config, dbPath.toString(), "policies.yaml");
        OfflinePacingSimulator.SimulationOutcome outcome2 =
                simulator.simulateSweepWithTrace(dataset, catalog, config, dbPath.toString(), "policies.yaml");

        assertThat(outcome1.report().formatJson(JSON_MAPPER)).isEqualTo(reportOnly.formatJson(JSON_MAPPER));
        assertThat(outcome1.trace().formatJson(JSON_MAPPER)).isEqualTo(outcome2.trace().formatJson(JSON_MAPPER));

        Path tracePath = tempDir.resolve("nested/trace.json");
        ByteArrayOutputStream cliOut = new ByteArrayOutputStream();
        ByteArrayOutputStream cliErr = new ByteArrayOutputStream();
        int code = PacingSimulatorCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--tag", "friend",
                    "--policies", DEFAULT_POLICIES.toString(),
                    "--sweep",
                    "--format", "json",
                    "--trace-out", tracePath.toString()
                },
                new PrintStream(cliOut, true, StandardCharsets.UTF_8),
                new PrintStream(cliErr, true, StandardCharsets.UTF_8));
        assertThat(code).isZero();
        assertThat(cliErr.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(Files.exists(tracePath)).isTrue();

        String rawTrace = Files.readString(tracePath, StandardCharsets.UTF_8);
        assertThat(rawTrace)
                .doesNotContain("SECRET_PEER_BODY_1")
                .doesNotContain("SECRET_HUMAN_REPLY_1")
                .doesNotContain("SECRET_PEER_QUIET_2")
                .doesNotContain("SECRET_DAEMON_REPLY");

        JsonNode traceNode = JSON_MAPPER.readTree(rawTrace);
        assertThat(traceNode.path("focus_half_life_sec").asDouble()).isEqualTo(150.0);
        assertThat(traceNode.path("contacts")).hasSize(1);
        JsonNode contactNode = traceNode.path("contacts").get(0);
        assertThat(contactNode.path("chat_id").asLong()).isEqualTo(501L);
        assertThat(contactNode.path("availability_windows")).hasSize(1);
        assertThat(contactNode.path("peer_messages")).hasSize(2);
        // Only authentic human reply included; daemon reply excluded
        assertThat(contactNode.path("human_replies")).hasSize(1);
        assertThat(contactNode.path("human_replies").get(0).path("delay_sec").asDouble()).isEqualTo(18.0);

        assertThat(traceNode.path("scenarios")).hasSize(4);
        JsonNode baseChat = traceNode.path("scenarios").get(0).path("chats").get(0);
        assertThat(baseChat.path("turns")).hasSize(2);
        assertThat(baseChat.path("focus_knots").size()).isGreaterThanOrEqualTo(4);
        assertThat(baseChat.path("in_chat_intervals")).hasSize(2);
        assertThat(baseChat.path("online_intervals")).hasSize(2);

        JsonNode dayTurn = baseChat.path("turns").get(0);
        assertThat(dayTurn.path("quiet_hours_clamped").asBoolean()).isFalse();
        assertThat(dayTurn.path("regime").asString()).isEqualTo("cold");
        assertThat(dayTurn.path("dwell_level").asString()).isEqualTo("high"); // trailing '?'
        assertThat(dayTurn.path("patience_value").asDouble()).isGreaterThan(0.0);

        JsonNode quietTurn = baseChat.path("turns").get(1);
        assertThat(quietTurn.path("quiet_hours_clamped").asBoolean()).isTrue();
        assertThat(quietTurn.path("regime").asString()).isEqualTo("quiet_clamped");
    }

    @Test
    void simulatorRespectsConfiguredHoldShapeDeterministically() throws Exception {
        Path dbPath = tempDir.resolve("shape-sim.db");
        createTgCadenceV12Db(dbPath);
        long dayBase = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond();

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 601L, "FriendShape");
            for (int i = 0; i < 10; i++) {
                long peerId = i * 2L + 1L;
                long ts = dayBase + i * 1200L;
                insertMessage(conn, 601L, peerId, 0, "peer", "hey " + i + "?", ts, null);
                insertMessage(conn, 601L, peerId + 1L, 1, "human", "yo " + i, ts + 20L, null);
            }
        }

        String baseYaml = Files.readString(DEFAULT_POLICIES, StandardCharsets.UTF_8);
        PolicyCatalog shape1 = new PolicyLoader().loadYaml(baseYaml.replace("hold_shape: 1.8", "hold_shape: 1.0"));
        PolicyCatalog shape3 = new PolicyLoader().loadYaml(baseYaml.replace("hold_shape: 1.8", "hold_shape: 3.0"));

        TraceDataset dataset = new MessagesDbTraceReader(JSON_MAPPER).load(dbPath, null, new Filter(Set.of(), "friend"));
        SimulationConfig config = SimulatorFixtures.simulationConfig(
                2.0, 77L, ZoneId.of("+03:00"), null, OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC);
        OfflinePacingSimulator simulator = new OfflinePacingSimulator();

        ScenarioResult r1 = simulator.simulate(dataset, shape1, config, dbPath.toString(), "shape1").scenarios().getFirst();
        ScenarioResult r3 = simulator.simulate(dataset, shape3, config, dbPath.toString(), "shape3").scenarios().getFirst();
        assertThat(r1.inChatDwellSec().p10()).isLessThan(r3.inChatDwellSec().p10());
    }

    @Test
    void inChatOverlapIngestionDelayAndTypingCreditScaleWithUniversalConfig() throws Exception {
        long dayBase = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond(); // 14:00 +03:00
        String sharedLongReply = "Sounds good to me, let me double check the schedule and send details.";
        String shortPeerText = "hi?"; // 3 chars -> clamped to min_ingestion_delay = 1000 ms
        String longPeerText = "x".repeat(200); // 200 chars -> 8.0s * jitter (~6.8..9.2s)

        Path shortDb = tempDir.resolve("ingestion-short.db");
        Path longDb = tempDir.resolve("ingestion-long.db");
        createSingleFriendInChatFollowupDb(shortDb, dayBase, shortPeerText, sharedLongReply);
        createSingleFriendInChatFollowupDb(longDb, dayBase, longPeerText, sharedLongReply);

        // Pin friend pickup_curve, hold, and zero burst_settle so turn 2 isolates ingestion delay scaling cleanly.
        String yaml = Files.readString(DEFAULT_POLICIES, StandardCharsets.UTF_8)
                .replace("base_min: 1s", "base_min: 0s")
                .replace("base_max: 2500ms", "base_max: 0s")
                .replaceFirst("(?ms)(friend:.*?pickup_curve:\\s*min_delay:\\s*)\\S+(\\s*max_delay:\\s*)\\S+", "$11s$21s")
                .replace("high_focus_mean_hold: 75s", "high_focus_mean_hold: 180s")
                .replace("low_focus_mean_hold: 8s", "low_focus_mean_hold: 180s");
        PolicyCatalog defaultBeatCatalog = new PolicyLoader().loadYaml(yaml);
        PolicyCatalog customBeatCatalog = new PolicyLoader().loadYaml(yaml
                .replace("min_ingestion_delay: 1s", "min_ingestion_delay: 800ms")
                .replace("max_ingestion_delay: 180s", "max_ingestion_delay: 3000ms")
                .replace("reading_chars_per_sec: 25.0", "reading_chars_per_sec: 50.0"));

        MessagesDbTraceReader reader = new MessagesDbTraceReader(JSON_MAPPER);
        TraceDataset shortDataset = reader.load(shortDb, null, new Filter(Set.of(), "friend"));
        TraceDataset longDataset = reader.load(longDb, null, new Filter(Set.of(), "friend"));
        SimulationConfig config = SimulatorFixtures.simulationConfig(
                6.0, 42L, ZoneId.of("+03:00"), null, OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC, true);
        OfflinePacingSimulator simulator = new OfflinePacingSimulator();

        SimulationTrace.TurnTrace shortTurn = simulator
                .simulateWithTrace(shortDataset, defaultBeatCatalog, config, shortDb.toString(), "default")
                .trace().scenarios().getFirst().chats().getFirst().turns().get(1);
        SimulationTrace.TurnTrace longTurn = simulator
                .simulateWithTrace(longDataset, defaultBeatCatalog, config, longDb.toString(), "default")
                .trace().scenarios().getFirst().chats().getFirst().turns().get(1);

        assertThat(shortTurn.daemonInChatAtTurnStart()).isTrue();
        assertThat(shortTurn.earlyRead()).isTrue();
        assertThat(shortTurn.unreadChars()).isEqualTo(shortPeerText.length());
        assertThat(longTurn.daemonInChatAtTurnStart()).isTrue();
        assertThat(longTurn.earlyRead()).isTrue();
        assertThat(longTurn.unreadChars()).isEqualTo(longPeerText.length());

        long actualShortDelayMs = shortTurn.typingStartAtMs() - shortTurn.turnStartMs();
        long actualLongDelayMs = longTurn.typingStartAtMs() - longTurn.turnStartMs();
        assertThat(actualShortDelayMs).isEqualTo(1000L);
        assertThat(actualLongDelayMs).isBetween(6800L, 9200L);
        assertThat(actualLongDelayMs).isGreaterThan(4500L); // no old 4.5s read_beat_max cap

        // When ingestion delay (longTurn ~8s) > llmLatency (6s), firstReplyAt = typingStartAt + firstBubbleTyping (> llmDoneAt)
        long shortPostLlmTypingMs = shortTurn.firstReplyAtMs() - shortTurn.llmDoneAtMs();
        long longPostLlmTypingMs = longTurn.firstReplyAtMs() - longTurn.llmDoneAtMs();
        assertThat(longTurn.firstReplyAtMs()).isGreaterThan(longTurn.typingStartAtMs());
        assertThat(shortPostLlmTypingMs).isLessThan(longPostLlmTypingMs);
        assertThat(shortPostLlmTypingMs).isEqualTo(3795L); // ~8.8s firstBubbleTyping minus (6s LLM - 1s ingestion) credit

        // Custom defaults.focus.{min_ingestion_delay,max_ingestion_delay,reading_chars_per_sec} propagate cleanly.
        SimulationTrace.TurnTrace customLongTurn = simulator
                .simulateWithTrace(longDataset, customBeatCatalog, config, longDb.toString(), "custom")
                .trace().scenarios().getFirst().chats().getFirst().turns().get(1);
        assertThat(customLongTurn.typingStartAtMs() - customLongTurn.turnStartMs()).isEqualTo(3000L);
        assertThat((customLongTurn.firstReplyAtMs() - customLongTurn.llmDoneAtMs()) - shortPostLlmTypingMs)
                .isEqualTo(2000L);
    }

    private static void createSingleFriendInChatFollowupDb(
            Path dbPath, long dayBase, String turn2PeerText, String turn2ReplyText) throws Exception {
        createTgCadenceV12Db(dbPath);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 701L, "FriendReadBeat");
            // Turn 1 opens the viewport (~10s after dayBase); Turn 2 arrives 25s after dayBase inside the 180s hold.
            insertMessage(conn, 701L, 1L, 0, "peer", "hey", dayBase, null);
            insertMessage(conn, 701L, 2L, 1, "human", "yo", dayBase + 15, null);
            insertMessage(conn, 701L, 3L, 0, "peer", turn2PeerText, dayBase + 25, null);
            insertMessage(conn, 701L, 4L, 1, "human", turn2ReplyText, dayBase + 45, null);
        }
    }

    private static ProfileMetrics findProfile(ScenarioResult scenario, String profile) {
        return scenario.perProfile().stream()
                .filter(p -> profile.equals(p.profile()))
                .findFirst()
                .orElseThrow();
    }

    private static void assertQuantileOrdering(QuantileStats stats) {
        assertThat(stats.count()).isPositive();
        assertThat(stats.p10()).isLessThanOrEqualTo(stats.p50());
        assertThat(stats.p50()).isLessThanOrEqualTo(stats.p90());
    }

    private static void createTgCadenceV12Db(Path dbPath) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE contacts (
                        chat_id                INTEGER PRIMARY KEY,
                        username               TEXT,
                        display_name           TEXT NOT NULL,
                        read_inbox_max_id      INTEGER NOT NULL DEFAULT 0,
                        last_human_activity_at INTEGER,
                        last_human_message_at  INTEGER,
                        created_at             INTEGER NOT NULL,
                        updated_at             INTEGER NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE messages (
                        rowid_pk         INTEGER PRIMARY KEY AUTOINCREMENT,
                        chat_id          INTEGER NOT NULL,
                        msg_id           INTEGER NOT NULL,
                        sender_id        INTEGER,
                        is_outgoing      INTEGER NOT NULL CHECK (is_outgoing IN (0, 1)),
                        origin           TEXT NOT NULL DEFAULT 'unknown'
                                         CHECK (origin IN ('human', 'daemon', 'peer', 'unknown')),
                        text             TEXT,
                        media_type       TEXT,
                        media_meta_json  TEXT,
                        reply_to_msg_id  INTEGER,
                        timestamp        INTEGER NOT NULL,
                        edited_at        INTEGER,
                        deleted_at       INTEGER,
                        reactions_json   TEXT,
                        ingested_at      INTEGER NOT NULL,
                        UNIQUE (chat_id, msg_id)
                    )
                    """);
        }
    }

    private static void createEnvoyDb(Path envoyDbPath) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE chat_settings (
                        chat_id                 INTEGER PRIMARY KEY,
                        tags_json               TEXT    NOT NULL DEFAULT '[]',
                        mode_override           TEXT    CHECK (mode_override IS NULL OR mode_override IN ('ignore', 'observe_only', 'shadow_draft', 'autonomous')),
                        external_peer_id        TEXT,
                        autonomy_paused         INTEGER NOT NULL DEFAULT 0 CHECK (autonomy_paused IN (0, 1)),
                        autonomy_paused_reason  TEXT,
                        paused_at               TEXT,
                        created_at              TEXT    NOT NULL,
                        updated_at              TEXT    NOT NULL
                    )
                    """);
        }
    }

    private static void insertContact(Connection conn, long chatId, String displayName) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO contacts (chat_id, display_name, created_at, updated_at)
                VALUES (?, ?, 1700000000, 1700000000)
                """)) {
            ps.setLong(1, chatId);
            ps.setString(2, displayName);
            ps.executeUpdate();
        }
    }

    private static void insertChatSettings(
            Connection conn, long chatId, String tagsJson, String modeOverride) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO chat_settings (chat_id, tags_json, mode_override, created_at, updated_at)
                VALUES (?, ?, ?, '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')
                """)) {
            ps.setLong(1, chatId);
            ps.setString(2, tagsJson);
            if (modeOverride == null) {
                ps.setNull(3, java.sql.Types.VARCHAR);
            } else {
                ps.setString(3, modeOverride);
            }
            ps.executeUpdate();
        }
    }

    private static void insertMessage(
            Connection conn,
            long chatId,
            long msgId,
            int isOutgoing,
            String origin,
            String text,
            long timestamp,
            Long deletedAt)
            throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO messages (chat_id, msg_id, is_outgoing, origin, text, timestamp, deleted_at, ingested_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, chatId);
            ps.setLong(2, msgId);
            ps.setInt(3, isOutgoing);
            ps.setString(4, origin);
            ps.setString(5, text);
            ps.setLong(6, timestamp);
            if (deletedAt == null) {
                ps.setNull(7, java.sql.Types.INTEGER);
            } else {
                ps.setLong(7, deletedAt);
            }
            ps.setLong(8, timestamp);
            ps.executeUpdate();
        }
    }

    private static byte[] sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return digest.digest(Files.readAllBytes(path));
    }

    @Test
    void honorsPerProfileAndPerChatFocusOverridesInSimulation() throws Exception {
        Path dbPath = tempDir.resolve("three-tier-focus.db");
        Path envoyDbPath = tempDir.resolve("three-tier-focus-envoy.db");
        createTgCadenceV12Db(dbPath);
        createEnvoyDb(envoyDbPath);

        long dayBase = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 301L, "DefaultFriend");
            insertContact(conn, 302L, "StickyFriend");
            for (int i = 0; i < 4; i++) {
                long ts = dayBase + i * 120L;
                insertMessage(conn, 301L, i + 1L, 0, "peer", "hey " + i, ts, null);
                insertMessage(conn, 302L, i + 1L, 0, "peer", "hey " + i, ts, null);
            }
        }
        try (Connection envoyConn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath())) {
            insertChatSettings(envoyConn, 301L, "[\"friend\"]", null);
            insertChatSettings(envoyConn, 302L, "[\"friend\"]", null);
        }

        String yaml = Files.readString(DEFAULT_POLICIES, StandardCharsets.UTF_8)
                .replace("chat_overrides: {}", """
                        chat_overrides:
                          302:
                            focus:
                              half_life: 600s
                              peer_message_boost: 0.45
                              pickup_exponent: 2.5
                              warm_min_delay: 1s
                              warm_max_delay: 2s
                              high_focus_mean_hold: 180s
                              low_focus_mean_hold: 30s
                        """);
        PolicyCatalog catalog = new PolicyLoader().loadYaml(yaml);
        TraceDataset dataset = new MessagesDbTraceReader(JSON_MAPPER).load(dbPath, envoyDbPath, Filter.none());
        SimulationConfig config = SimulatorFixtures.simulationConfig(
                2.0, 42L, ZoneId.of("+03:00"), null, OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC);

        SimulationTrace trace = new OfflinePacingSimulator()
                .simulateWithTrace(dataset, catalog, config, dbPath.toString(), "three-tier")
                .trace();
        List<SimulationTrace.ChatTrace> chats = trace.scenarios().getFirst().chats();
        SimulationTrace.ChatTrace chat301 = chats.stream().filter(c -> c.chatId() == 301L).findFirst().orElseThrow();
        SimulationTrace.ChatTrace chat302 = chats.stream().filter(c -> c.chatId() == 302L).findFirst().orElseThrow();

        // Chat 302 has higher peer_message_boost (0.45 vs 0.10) and longer hold (30s..180s vs 8s..75s)
        assertThat(chat302.turns().getFirst().focusAtSettle())
                .isGreaterThan(chat301.turns().getFirst().focusAtSettle());
        assertThat(chat302.turns().getFirst().holdInChatSec())
                .isGreaterThan(chat301.turns().getFirst().holdInChatSec());
    }

    @Test
    void mediaGraceExtendsBurstSettleForCaptionMediaAndClampsToMaxWait() throws Exception {
        long dayBase = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond(); // 14:00 +03:00
        Path dbPath = tempDir.resolve("media-grace.db");
        createTgCadenceV12Db(dbPath);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 801L, "PhotoFollowup");
            insertContact(conn, 802L, "PlainTextFollowup");
            insertContact(conn, 803L, "StickerFollowup");
            insertContact(conn, 804L, "VideoSingle");

            // 801: caption-prone media ("PHOTO", case-insensitive) + follow-up at +3s (< 2s + 2.5s = 4.5s) -> 1 burst.
            insertMessageWithMedia(conn, 801L, 1L, 0, "peer", null, "PHOTO", dayBase);
            insertMessageWithMedia(conn, 801L, 2L, 0, "peer", "look at this", null, dayBase + 3);

            // 802: plain text + follow-up at +3s (> 2s base) -> 2 bursts / 2 turns.
            insertMessageWithMedia(conn, 802L, 1L, 0, "peer", "hey", null, dayBase);
            insertMessageWithMedia(conn, 802L, 2L, 0, "peer", "look at this", null, dayBase + 3);

            // 803: non-caption media ("sticker") + follow-up at +3s (> 2s base) -> 2 bursts / 2 turns.
            insertMessageWithMedia(conn, 803L, 1L, 0, "peer", null, "sticker", dayBase);
            insertMessageWithMedia(conn, 803L, 2L, 0, "peer", "haha", null, dayBase + 3);

            // 804: caption-prone "Document" single message to test exact un-clamped and max_wait-clamped settle time.
            insertMessageWithMedia(conn, 804L, 1L, 0, "peer", null, "Document", dayBase);
        }

        String baseYaml = Files.readString(DEFAULT_POLICIES, StandardCharsets.UTF_8)
                .replace("base_min: 1s", "base_min: 2s")
                .replace("base_max: 2500ms", "base_max: 2s")
                .replace("media_grace: 2500ms", "media_grace: 2500ms")
                .replace("max_wait: 20s", "max_wait: 10s")
                .replace("warm_min_delay: 1s", "warm_min_delay: 0s")
                .replace("warm_max_delay: 4s", "warm_max_delay: 0s")
                .replaceFirst("(?ms)(friend:.*?pickup_curve:\\s*min_delay:\\s*)\\S+(\\s*max_delay:\\s*)\\S+", "$10s$20s");
        PolicyCatalog unclampedCatalog = new PolicyLoader().loadYaml(baseYaml);
        PolicyCatalog clampedCatalog = new PolicyLoader().loadYaml(baseYaml
                .replace("media_grace: 2500ms", "media_grace: 3s")
                .replace("max_wait: 10s", "max_wait: 4s"));

        TraceDataset dataset = new MessagesDbTraceReader(JSON_MAPPER).load(dbPath, null, new Filter(Set.of(), "friend"));
        SimulationConfig config = SimulatorFixtures.simulationConfig(
                2.0, 42L, ZoneId.of("+03:00"), null, OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC);
        OfflinePacingSimulator simulator = new OfflinePacingSimulator();

        List<SimulationTrace.ChatTrace> unclampedChats = simulator
                .simulateWithTrace(dataset, unclampedCatalog, config, dbPath.toString(), "unclamped")
                .trace().scenarios().getFirst().chats();

        SimulationTrace.ChatTrace photoChat = findChat(unclampedChats, 801L);
        SimulationTrace.ChatTrace plainChat = findChat(unclampedChats, 802L);
        SimulationTrace.ChatTrace stickerChat = findChat(unclampedChats, 803L);
        SimulationTrace.ChatTrace docChat = findChat(unclampedChats, 804L);

        assertThat(photoChat.turns()).hasSize(1);
        assertThat(photoChat.turns().getFirst().burstMsgCount()).isEqualTo(2);
        // Plain follow-up after photo resets remaining grace to normal 2s base: settledAt = lastArrival + 2000ms.
        assertThat(photoChat.turns().getFirst().burstSettledMs() - photoChat.turns().getFirst().lastArrivalMs())
                .isEqualTo(2000L);

        assertThat(plainChat.turns()).hasSize(2);
        assertThat(stickerChat.turns()).hasSize(2);
        assertThat(docChat.turns()).hasSize(1);
        assertThat(docChat.turns().getFirst().burstSettledMs() - docChat.turns().getFirst().firstArrivalMs())
                .isEqualTo(4500L);

        // With max_wait=4s and base(2s)+media_grace(3s)=5s, settle clamps to firstArrival + 4000ms.
        List<SimulationTrace.ChatTrace> clampedChats = simulator
                .simulateWithTrace(dataset, clampedCatalog, config, dbPath.toString(), "clamped")
                .trace().scenarios().getFirst().chats();
        SimulationTrace.ChatTrace clampedDoc = findChat(clampedChats, 804L);
        assertThat(clampedDoc.turns().getFirst().burstSettledMs() - clampedDoc.turns().getFirst().firstArrivalMs())
                .isEqualTo(4000L);
    }

    @Test
    void inChatEarlyReadDeductsSettleElapsedSecWithoutFloorAndSimulatesMediaDurations() throws Exception {
        long dayBase = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond(); // 14:00 +03:00
        String sharedReply = "Sounds good to me, let me double check the schedule and send details.";
        String seventyChars = "x".repeat(70); // 70 / 25 = 2.8s * jitter (~2.38..3.22s)
        String elevenChars = "you coming?"; // 11 / 25 = 0.44s -> clamped to 1.0s

        Path creditedDb = tempDir.resolve("settle-deduct-credited.db");
        Path flooredDb = tempDir.resolve("settle-deduct-floored.db");
        createSingleFriendInChatFollowupDb(creditedDb, dayBase, seventyChars, sharedReply);
        createSingleFriendInChatFollowupDb(flooredDb, dayBase, elevenChars, sharedReply);

        String yaml = Files.readString(DEFAULT_POLICIES, StandardCharsets.UTF_8)
                .replace("base_min: 1s", "base_min: 1500ms")
                .replace("base_max: 2500ms", "base_max: 1500ms")
                .replaceFirst("(?ms)(friend:.*?pickup_curve:\\s*min_delay:\\s*)\\S+(\\s*max_delay:\\s*)\\S+", "$11s$21s")
                .replace("high_focus_mean_hold: 75s", "high_focus_mean_hold: 180s")
                .replace("low_focus_mean_hold: 8s", "low_focus_mean_hold: 180s");
        PolicyCatalog catalog = new PolicyLoader().loadYaml(yaml);

        MessagesDbTraceReader reader = new MessagesDbTraceReader(JSON_MAPPER);
        TraceDataset creditedDataset = reader.load(creditedDb, null, new Filter(Set.of(), "friend"));
        TraceDataset flooredDataset = reader.load(flooredDb, null, new Filter(Set.of(), "friend"));
        SimulationConfig config = SimulatorFixtures.simulationConfig(
                6.0, 42L, ZoneId.of("+03:00"), null, OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC, true);
        OfflinePacingSimulator simulator = new OfflinePacingSimulator();

        SimulationTrace.TurnTrace creditedTurn = simulator
                .simulateWithTrace(creditedDataset, catalog, config, creditedDb.toString(), "credited")
                .trace().scenarios().getFirst().chats().getFirst().turns().get(1);
        assertThat(creditedTurn.daemonInChatAtTurnStart()).isTrue();
        assertThat(creditedTurn.earlyRead()).isTrue();
        assertThat(creditedTurn.burstSettledMs() - creditedTurn.lastArrivalMs()).isEqualTo(1500L);
        // 70 chars (~2.69s with seed 42) - 1.5s settle = 1190ms
        assertThat(creditedTurn.typingStartAtMs() - creditedTurn.turnStartMs()).isEqualTo(1190L);

        SimulationTrace.TurnTrace flooredTurn = simulator
                .simulateWithTrace(flooredDataset, catalog, config, flooredDb.toString(), "floored")
                .trace().scenarios().getFirst().chats().getFirst().turns().get(1);
        assertThat(flooredTurn.daemonInChatAtTurnStart()).isTrue();
        assertThat(flooredTurn.earlyRead()).isTrue();
        assertThat(flooredTurn.burstSettledMs() - flooredTurn.lastArrivalMs()).isEqualTo(1500L);
        // 1.0s - 1.5s -> clamped to 0ms (no 0.5s floor)
        assertThat(flooredTurn.typingStartAtMs() - flooredTurn.turnStartMs()).isZero();

        // Voice note duration_sec (90s -> 72s * jitter) and document fallback (~8s / 1.25 = 6.4s * jitter) in simulator
        Path mediaDb = tempDir.resolve("media-sim.db");
        createTgCadenceV12Db(mediaDb);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + mediaDb.toAbsolutePath())) {
            insertContact(conn, 702L, "VoicePeer");
            insertContact(conn, 703L, "DocPeer");
            insertMessageWithMediaMeta(conn, 702L, 1L, 0, "peer", null, "voice", "{\"duration_sec\":90.0}", dayBase);
            insertMessageWithMediaMeta(conn, 703L, 1L, 0, "peer", null, "document", null, dayBase);
        }
        TraceDataset mediaDataset = reader.load(mediaDb, null, new Filter(Set.of(), "friend"));
        SimulationTrace mediaTrace = simulator
                .simulateWithTrace(mediaDataset, catalog, config, mediaDb.toString(), "media")
                .trace();
        SimulationTrace.TurnTrace voiceTurn = findChat(mediaTrace.scenarios().getFirst().chats(), 702L).turns().getFirst();
        SimulationTrace.TurnTrace docTurn = findChat(mediaTrace.scenarios().getFirst().chats(), 703L).turns().getFirst();
        assertThat(voiceTurn.earlyRead()).isFalse();
        assertThat(voiceTurn.readAtMs()).isEqualTo(voiceTurn.llmDoneAtMs());
        assertThat(voiceTurn.typingStartAtMs() - voiceTurn.llmDoneAtMs()).isBetween(61_200L, 82_800L);
        assertThat(docTurn.typingStartAtMs() - docTurn.llmDoneAtMs()).isBetween(5_440L, 7_360L);
    }

    private static void insertMessageWithMediaMeta(
            Connection conn,
            long chatId,
            long msgId,
            int isOutgoing,
            String origin,
            String text,
            String mediaType,
            String mediaMetaJson,
            long timestamp)
            throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO messages (chat_id, msg_id, is_outgoing, origin, text, media_type, media_meta_json, timestamp, ingested_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, chatId);
            ps.setLong(2, msgId);
            ps.setInt(3, isOutgoing);
            ps.setString(4, origin);
            if (text == null) {
                ps.setNull(5, java.sql.Types.VARCHAR);
            } else {
                ps.setString(5, text);
            }
            if (mediaType == null) {
                ps.setNull(6, java.sql.Types.VARCHAR);
            } else {
                ps.setString(6, mediaType);
            }
            if (mediaMetaJson == null) {
                ps.setNull(7, java.sql.Types.VARCHAR);
            } else {
                ps.setString(7, mediaMetaJson);
            }
            ps.setLong(8, timestamp);
            ps.setLong(9, timestamp);
            ps.executeUpdate();
        }
    }

    private static SimulationTrace.ChatTrace findChat(List<SimulationTrace.ChatTrace> chats, long chatId) {
        return chats.stream()
                .filter(c -> c.chatId() == chatId)
                .findFirst()
                .orElseThrow();
    }

    private static void insertMessageWithMedia(
            Connection conn,
            long chatId,
            long msgId,
            int isOutgoing,
            String origin,
            String text,
            String mediaType,
            long timestamp)
            throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO messages (chat_id, msg_id, is_outgoing, origin, text, media_type, timestamp, ingested_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, chatId);
            ps.setLong(2, msgId);
            ps.setInt(3, isOutgoing);
            ps.setString(4, origin);
            if (text == null) {
                ps.setNull(5, java.sql.Types.VARCHAR);
            } else {
                ps.setString(5, text);
            }
            if (mediaType == null) {
                ps.setNull(6, java.sql.Types.VARCHAR);
            } else {
                ps.setString(6, mediaType);
            }
            ps.setLong(7, timestamp);
            ps.setLong(8, timestamp);
            ps.executeUpdate();
        }
    }
}
