package com.impatient0.envoy.eval;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ReplayEvalCliTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
    }

    @Test
    void helpDocumentsAllEvalFlags() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        int code = ReplayEvalCli.run(
                new String[] {"--help"},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));

        assertThat(code).isZero();
        assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(out.toString(StandardCharsets.UTF_8))
                .contains("--db <path>")
                .contains("--envoy-db <path>")
                .contains("chat_pragmatics_profiles")
                .contains("sticker_visual_cache")
                .contains("--style-profile-json <path>")
                .contains("v1.7/v1.8")
                .contains("--app-config <path>")
                .contains("--dry-run-prompts")
                .contains("--prompt-variant <id>")
                .contains("--compare <v1,v2,...>")
                .contains("--diff <report.json>")
                .contains("--format <markdown|json|html>")
                .contains("--out <path>");
    }

    @Test
    void runsEndToEndAgainstWireMockWithAppConfigEnvInterpolationStyleJsonAndOutputsMarkdownAndJson() throws Exception {
        Path dbPath = tempDir.resolve("messages.db");
        Path envoyDbPath = tempDir.resolve("envoy.db");
        Path styleJsonPath = tempDir.resolve("style.json");
        Path appConfigPath = tempDir.resolve("app.yaml");
        Path mdOutPath = tempDir.resolve("reports/eval.md");

        createSampleDb(dbPath, envoyDbPath);

        Files.writeString(styleJsonPath, """
                {
                  "sample_size_turns": 5,
                  "latest_owner_msg_id": 2,
                  "top_emojis": ["🔥"],
                  "top_reactions": ["👍"],
                  "metrics": {
                    "mean_bubbles": 1.5,
                    "median_bubble_chars": 12,
                    "lowercase_frac": 0.9,
                    "trailing_period_frac": 0.0,
                    "emoji_rate": 0.1,
                    "sticker_share": 0.0,
                    "reaction_rate": 0.2
                  },
                  "candidates": [
                    {
                      "snippet_id": "s1",
                      "kind": "reply",
                      "messages": [
                        {"msg_id": 1, "role": "peer", "timestamp": 1764310000, "text": "привет!", "reply_to_msg_id": null, "media_type": null, "sticker_emoji": null, "reactions": []},
                        {"msg_id": 2, "role": "owner", "timestamp": 1764310010, "text": "даров", "reply_to_msg_id": null, "media_type": null, "sticker_emoji": null, "reactions": []}
                      ]
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(appConfigPath, """
                envoy:
                  llm:
                    default-provider: ${EVAL_PROVIDER:openrouter}
                    connect-timeout: 5s
                    request-timeout: 15s
                    providers:
                      openrouter:
                        preset: openrouter
                        base-url: ${EVAL_OPENROUTER_URL:http://127.0.0.1:9999/v1}
                        api-key: ${EVAL_OPENROUTER_KEY:}
                        max-tokens: 512
                        app-title: EnvoyEval
                    model-routes:
                      "[moonshotai/kimi-k3.1-pro]":
                        provider: openrouter
                        openrouter-provider:
                          order:
                            - wafer
                          allow-fallbacks: true
                  runner:
                    owner-profile-path: nonexistent-owner-profile.md
                    max-initial-history-messages: 100
                    max-tool-rounds: 3
                """, StandardCharsets.UTF_8);

        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-cli-1",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "tool_calls": [{
                                        "id": "call_1",
                                        "type": "function",
                                        "function": {
                                          "name": "send_message",
                                          "arguments": "{\\"bubbles\\":[{\\"text\\":\\"супер\\"},{\\"text\\":\\"до вечера\\"}]}"
                                        }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 500,
                                    "completion_tokens": 14,
                                    "cache_creation_input_tokens": 400,
                                    "cache_read_input_tokens": 300,
                                    "cost": 0.0011
                                  }
                                }
                                """)));

        Map<String, String> env = Map.of(
                "EVAL_OPENROUTER_URL", wireMock.baseUrl() + "/openrouter/v1",
                "EVAL_OPENROUTER_KEY", "wiremock-secret-key");

        // 1. Markdown output written to --out with --reasoning-effort override and --tag filter
        ByteArrayOutputStream mdStdout = new ByteArrayOutputStream();
        ByteArrayOutputStream mdErr = new ByteArrayOutputStream();
        int mdCode = ReplayEvalCli.run(
                new String[] {
                    "--db=" + dbPath,
                    "--envoy-db=" + envoyDbPath,
                    "--style-profile-json", styleJsonPath.toString(),
                    "--app-config", appConfigPath.toString(),
                    "--tag", "friend",
                    "--reasoning-effort", "low",
                    "--windows=1",
                    "--turns-per-window=2",
                    "--session-gap-min=60",
                    "--seed=7",
                    "--format", "markdown",
                    "--out", mdOutPath.toString()
                },
                new PrintStream(mdStdout, true, StandardCharsets.UTF_8),
                new PrintStream(mdErr, true, StandardCharsets.UTF_8),
                env::get);

        assertThat(mdCode).isZero();
        assertThat(mdErr.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(mdStdout.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(mdOutPath).exists();
        String markdown = Files.readString(mdOutPath, StandardCharsets.UTF_8);
        assertThat(markdown)
                .contains("# Envoy Offline Historical Replay Evaluation")
                .contains("## Aggregate Token, Cache, Cost & Latency Summary")
                .contains("## Style-Tell Lint Comparison")
                .contains("reasoning_effort=`low`")
                .contains("**Style Profile:** `json`")
                .contains("супер");

        wireMock.verify(2, postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.reasoning.effort", com.github.tomakehurst.wiremock.client.WireMock.equalTo("low")))
                .withRequestBody(matchingJsonPath("$.provider.order[0]", com.github.tomakehurst.wiremock.client.WireMock.equalTo("wafer"))));

        // 2. JSON output to stdout with --dry-run-prompts (0 extra WireMock calls)
        wireMock.resetRequests();
        ByteArrayOutputStream jsonOut = new ByteArrayOutputStream();
        ByteArrayOutputStream jsonErr = new ByteArrayOutputStream();
        int dryCode = ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--tag", "friend",
                    "--windows", "1",
                    "--turns-per-window", "2",
                    "--format", "json",
                    "--dry-run-prompts"
                },
                new PrintStream(jsonOut, true, StandardCharsets.UTF_8),
                new PrintStream(jsonErr, true, StandardCharsets.UTF_8),
                env::get);

        assertThat(dryCode).isZero();
        assertThat(jsonErr.toString(StandardCharsets.UTF_8)).isEmpty();
        wireMock.verify(0, postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));

        JsonNode reportJson = JSON_MAPPER.readTree(jsonOut.toString(StandardCharsets.UTF_8));
        assertThat(reportJson.path("dry_run").asBoolean()).isTrue();
        assertThat(reportJson.path("windows_sampled").asInt()).isEqualTo(1);
        assertThat(reportJson.path("total_turns").asInt()).isEqualTo(2);
        assertThat(reportJson.path("turns")).hasSize(2);
        assertThat(reportJson.path("style_tells").path("historical_baseline").path("total_turns").asInt()).isEqualTo(2);
    }

    @Test
    void compareAndDiffAndHtmlFormatWorkOfflineAndValidateFlags() throws Exception {
        Path dbPath = tempDir.resolve("messages-compare.db");
        Path envoyDbPath = tempDir.resolve("envoy-compare.db");
        createSampleDb(dbPath, envoyDbPath);

        // 1. --compare both variants in dry-run JSON
        ByteArrayOutputStream cmpJsonOut = new ByteArrayOutputStream();
        ByteArrayOutputStream cmpJsonErr = new ByteArrayOutputStream();
        int cmpCode = ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyDbPath.toString(),
                    "--chat-id", "101",
                    "--windows", "1",
                    "--turns-per-window", "2",
                    "--compare", "baseline,flat_cold_start",
                    "--format", "json",
                    "--dry-run-prompts"
                },
                new PrintStream(cmpJsonOut, true, StandardCharsets.UTF_8),
                new PrintStream(cmpJsonErr, true, StandardCharsets.UTF_8));
        assertThat(cmpCode).isZero();
        assertThat(cmpJsonErr.toString(StandardCharsets.UTF_8)).isEmpty();
        JsonNode cmpNode = JSON_MAPPER.readTree(cmpJsonOut.toString(StandardCharsets.UTF_8));
        assertThat(cmpNode.path("baseline_arm_id").asString()).isEqualTo("baseline");
        assertThat(cmpNode.path("arms")).hasSize(2);
        assertThat(cmpNode.path("arms").get(1).path("prompt_variant").asString()).isEqualTo("flat_cold_start");

        // 2. Save 2 separate reports via --prompt-variant, then --diff them offline into HTML dir
        Path r1Path = tempDir.resolve("reports/r1.json");
        Path r2Path = tempDir.resolve("reports/r2.json");
        assertThat(ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyDbPath.toString(),
                    "--chat-id", "101",
                    "--windows", "1",
                    "--turns-per-window", "2",
                    "--prompt-variant", "baseline",
                    "--format", "json",
                    "--dry-run-prompts",
                    "--out", r1Path.toString()
                },
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8))).isZero();
        assertThat(ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyDbPath.toString(),
                    "--chat-id", "101",
                    "--windows", "1",
                    "--turns-per-window", "2",
                    "--prompt-variant", "flat_cold_start",
                    "--format", "json",
                    "--dry-run-prompts",
                    "--out", r2Path.toString()
                },
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8))).isZero();

        Path htmlOutDir = tempDir.resolve("html-diff");
        ByteArrayOutputStream diffErr = new ByteArrayOutputStream();
        int diffCode = ReplayEvalCli.run(
                new String[] {
                    "--diff", r1Path.toString(),
                    "--diff", r2Path.toString(),
                    "--format", "html",
                    "--out", htmlOutDir.toString()
                },
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(diffErr, true, StandardCharsets.UTF_8));
        assertThat(diffCode).isZero();
        assertThat(diffErr.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(htmlOutDir.resolve("index.html")).exists();
        assertThat(htmlOutDir.resolve("window-0.html")).exists();
        assertThat(Files.readString(htmlOutDir.resolve("index.html"), StandardCharsets.UTF_8))
                .contains("baseline")
                .contains("flat_cold_start")
                .contains("window-0.html");

        // 3. Comma-separated --diff in markdown mode
        ByteArrayOutputStream diffMdOut = new ByteArrayOutputStream();
        int diffMdCode = ReplayEvalCli.run(
                new String[] {
                    "--diff", r1Path + "," + r2Path,
                    "--format", "markdown"
                },
                new PrintStream(diffMdOut, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        assertThat(diffMdCode).isZero();
        assertThat(diffMdOut.toString(StandardCharsets.UTF_8))
                .contains("# Envoy Offline Replay A/B Comparison")
                .contains("flat_cold_start");

        // 4. Single-report --format html --out <dir>
        Path singleHtmlDir = tempDir.resolve("html-single");
        int singleHtmlCode = ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyDbPath.toString(),
                    "--chat-id", "101",
                    "--windows", "1",
                    "--turns-per-window", "2",
                    "--format", "html",
                    "--out", singleHtmlDir.toString(),
                    "--dry-run-prompts"
                },
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        assertThat(singleHtmlCode).isZero();
        assertThat(singleHtmlDir.resolve("index.html")).exists();
        assertThat(singleHtmlDir.resolve("window-0.html")).exists();

        // 5. Validation errors (exit code 2)
        PrintStream sink = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        assertThat(ReplayEvalCli.run(
                new String[] {"--db", dbPath.toString(), "--format", "html"}, sink, sink)).isEqualTo(2);
        assertThat(ReplayEvalCli.run(
                new String[] {"--diff", r1Path.toString()}, sink, sink)).isEqualTo(2);
        assertThat(ReplayEvalCli.run(
                new String[] {"--db", dbPath.toString(), "--prompt-variant", "bogus"}, sink, sink)).isEqualTo(2);
        assertThat(ReplayEvalCli.run(
                new String[] {"--db", dbPath.toString(), "--prompt-variant", "flat_cold_start", "--compare", "baseline,flat_cold_start"},
                sink, sink)).isEqualTo(2);
        assertThat(ReplayEvalCli.run(
                new String[] {"--diff", r1Path.toString(), "--diff", r2Path.toString(), "--db", dbPath.toString()},
                sink, sink)).isEqualTo(2);
    }

    @Test
    void composesV6PolicyOverridesFromEnvoyDbIntoDryRunPrompts() throws Exception {
        Path dbPath = tempDir.resolve("messages-v6.db");
        Path envoyDbPath = tempDir.resolve("envoy-v6.db");
        long t0 = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE contacts (chat_id INTEGER PRIMARY KEY, username TEXT, display_name TEXT)");
            st.execute("CREATE TABLE messages (chat_id INTEGER NOT NULL, msg_id INTEGER NOT NULL, is_outgoing INTEGER NOT NULL, origin TEXT NOT NULL, text TEXT, timestamp INTEGER NOT NULL)");
            st.execute("INSERT INTO contacts VALUES (101, 'alice', 'Alice')");
            st.execute("INSERT INTO contacts VALUES (102, 'bob', 'Bob')");
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO messages VALUES (?, ?, ?, ?, ?, ?)")) {
                insertMsg(ps, 101L, 1L, 0, "peer", "hey", t0);
                insertMsg(ps, 101L, 2L, 1, "human", "hi!", t0 + 15);
                insertMsg(ps, 101L, 3L, 0, "peer", "free tonight?", t0 + 30);
                insertMsg(ps, 101L, 4L, 1, "human", "yep!", t0 + 45);
                insertMsg(ps, 102L, 1L, 0, "peer", "work ping", t0 + 60);
                insertMsg(ps, 102L, 2L, 1, "human", "pong", t0 + 75);
                insertMsg(ps, 102L, 3L, 0, "peer", "follow up", t0 + 90);
                insertMsg(ps, 102L, 4L, 1, "human", "ack", t0 + 105);
            }
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE chat_settings (
                        chat_id INTEGER PRIMARY KEY,
                        tags_json TEXT NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE policy_overrides (
                        scope_type TEXT NOT NULL,
                        scope_key TEXT NOT NULL,
                        field_path TEXT NOT NULL,
                        value_json TEXT NOT NULL,
                        updated_at TEXT NOT NULL,
                        updated_by TEXT NOT NULL,
                        PRIMARY KEY (scope_type, scope_key, field_path)
                    )
                    """);
            st.execute("INSERT INTO chat_settings VALUES (101, '[\"friend\"]'), (102, '[\"client\"]')");
            st.execute("""
                    INSERT INTO policy_overrides VALUES
                    ('primary_profile', 'friend', 'reasoning_effort', '"high"', '2026-12-01T00:00:00Z', 'admin'),
                    ('chat', '101', 'model', '"openai/gpt-5-eval"', '2026-12-01T00:00:00Z', 'admin'),
                    ('chat', '101', 'toolpack', '"none"', '2026-12-01T00:00:00Z', 'admin'),
                    ('chat', '102', 'mode', '"ignore"', '2026-12-01T00:00:00Z', 'admin')
                    """);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyDbPath.toString(),
                    "--windows", "5",
                    "--turns-per-window", "2",
                    "--format", "json",
                    "--dry-run-prompts"
                },
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));

        assertThat(code).isZero();
        assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
        JsonNode reportJson = JSON_MAPPER.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(reportJson.path("total_turns").asInt()).isEqualTo(2);
        assertThat(reportJson.path("turns").get(0).path("chat_id").asLong()).isEqualTo(101L);
        assertThat(reportJson.path("turns").get(1).path("chat_id").asLong()).isEqualTo(101L);
        JsonNode window = reportJson.path("windows").get(0);
        assertThat(window.path("model").asString()).isEqualTo("openai/gpt-5-eval");
        assertThat(window.path("reasoning_effort").asString()).isEqualTo("high");
        assertThat(window.path("tool_names").toString()).doesNotContain("send_message");
    }

    @Test
    void rejectsInvalidUsageAndMissingFilesWithProperExitCodes() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        int missingDbArg = ReplayEvalCli.run(
                new String[] {},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertThat(missingDbArg).isEqualTo(2);

        int badEffort = ReplayEvalCli.run(
                new String[] {"--db", "foo.db", "--reasoning-effort", "extreme"},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertThat(badEffort).isEqualTo(2);

        int unknownFlag = ReplayEvalCli.run(
                new String[] {"--db", "foo.db", "--bogus"},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertThat(unknownFlag).isEqualTo(2);

        int missingDbFile = ReplayEvalCli.run(
                new String[] {"--db", tempDir.resolve("does-not-exist.db").toString()},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertThat(missingDbFile).isEqualTo(1);
    }

    @Test
    void readsCachedChatStyleProfilesFromEnvoyDbWhenFlagSupplied() throws Exception {
        Path dbPath = tempDir.resolve("messages-curated.db");
        Path envoyDbPath = tempDir.resolve("envoy-curated.db");
        createSampleDb(dbPath, envoyDbPath);

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE chat_style_profiles (
                        chat_id INTEGER PRIMARY KEY,
                        curated_json TEXT,
                        metrics_json TEXT,
                        status TEXT NOT NULL,
                        source_sample_turns INTEGER NOT NULL DEFAULT 0,
                        source_latest_msg_id INTEGER,
                        curated_model TEXT,
                        curated_at TEXT,
                        pinned INTEGER NOT NULL DEFAULT 0,
                        updated_at TEXT NOT NULL
                    )
                    """);
            st.execute("""
                    INSERT INTO chat_style_profiles (
                        chat_id, curated_json, metrics_json, status,
                        source_sample_turns, source_latest_msg_id, curated_model, curated_at, pinned, updated_at
                    ) VALUES (
                        101,
                        '{"pragmatic_notes":["uses brisk lowercase banter"],"excerpts":[{"snippet_id":"s1","slot":"multi_bubble_reply","why":"test","messages":[{"msg_id":1,"role":"peer","timestamp":1764586800,"text":"привет","reply_to_msg_id":null,"media_type":null,"sticker_emoji":null,"reactions":[]},{"msg_id":2,"role":"owner","timestamp":1764586820,"text":"даров!!","reply_to_msg_id":null,"media_type":null,"sticker_emoji":null,"reactions":[]}]}],"top_emojis":[],"top_reactions":["👍"]}',
                        '{"mean_bubbles":2.0,"median_bubble_chars":14,"lowercase_frac":0.95,"trailing_period_frac":0.0,"emoji_rate":0.05,"sticker_share":0.0,"reaction_rate":0.10}',
                        'ready',
                        12,
                        2,
                        'anthropic/claude-sonnet-5.5',
                        '2026-12-08T10:00:00Z',
                        0,
                        '2026-12-08T10:00:00Z'
                    )
                    """);
        }

        ByteArrayOutputStream jsonOut = new ByteArrayOutputStream();
        ByteArrayOutputStream jsonErr = new ByteArrayOutputStream();
        int code = ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyDbPath.toString(),
                    "--chat-id", "101",
                    "--windows", "1",
                    "--turns-per-window", "2",
                    "--format", "json",
                    "--dry-run-prompts"
                },
                new PrintStream(jsonOut, true, StandardCharsets.UTF_8),
                new PrintStream(jsonErr, true, StandardCharsets.UTF_8));

        assertThat(code).isZero();
        assertThat(jsonErr.toString(StandardCharsets.UTF_8)).isEmpty();
        JsonNode reportJson = JSON_MAPPER.readTree(jsonOut.toString(StandardCharsets.UTF_8));
        assertThat(reportJson.path("windows").get(0).path("used_frozen_style_profile").asBoolean()).isTrue();
        assertThat(reportJson.path("windows").get(0).path("style_profile_source").asString()).isEqualTo("curated");

        ByteArrayOutputStream mdOut = new ByteArrayOutputStream();
        ByteArrayOutputStream mdErr = new ByteArrayOutputStream();
        int mdCode = ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyDbPath.toString(),
                    "--chat-id", "101",
                    "--windows", "1",
                    "--turns-per-window", "2",
                    "--format", "markdown",
                    "--dry-run-prompts"
                },
                new PrintStream(mdOut, true, StandardCharsets.UTF_8),
                new PrintStream(mdErr, true, StandardCharsets.UTF_8));
        assertThat(mdCode).isZero();
        assertThat(mdErr.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(mdOut.toString(StandardCharsets.UTF_8)).contains("**Style Profile:** `curated`");
    }

    @Test
    void loadsV10PragmaticsAndStickerVisualCacheFromEnvoyDbInDryRun() throws Exception {
        Path dbPath = tempDir.resolve("messages-pragmatics.db");
        Path envoyDbPath = tempDir.resolve("envoy-pragmatics.db");
        createSampleDb(dbPath, envoyDbPath);

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE sticker_visual_cache (
                        sticker_id TEXT PRIMARY KEY,
                        sticker_set_name TEXT,
                        sticker_emoji TEXT,
                        animated INTEGER NOT NULL DEFAULT 0,
                        visual_summary TEXT NOT NULL,
                        vision_model TEXT,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE chat_pragmatics_profiles (
                        chat_id INTEGER PRIMARY KEY,
                        stickers_json TEXT,
                        emojis_json TEXT,
                        reactions_json TEXT,
                        status TEXT NOT NULL,
                        source_sample_msgs INTEGER NOT NULL DEFAULT 0,
                        source_latest_msg_id INTEGER,
                        curated_model TEXT,
                        curated_at TEXT,
                        pinned INTEGER NOT NULL DEFAULT 0,
                        updated_at TEXT NOT NULL
                    )
                    """);
            st.execute("""
                    INSERT INTO sticker_visual_cache VALUES (
                        'stk_101', 'cats', '💀', 0, 'wide-eyed cat', 'vis', '2026-12-08T10:00:00Z', '2026-12-08T10:00:00Z'
                    )
                    """);
            st.execute("""
                    INSERT INTO chat_pragmatics_profiles VALUES (
                        101,
                        '[{"sticker_id":"stk_101","sticker_set_name":"cats","sticker_emoji":"💀","animated":false,"owner_send_count":4,"when_to_use":"panic","tone":"dry","disabled":false}]',
                        '[{"emoji":"🔥","owner_send_count":3,"meaning_and_register":"hype"}]',
                        '[{"emoji":"👍","owner_reaction_count":5,"when_to_use":"ack"}]',
                        'ready', 4, 4, 'cur-model', '2026-12-08T10:00:00Z', 0, '2026-12-08T10:00:00Z'
                    )
                    """);
        }

        ByteArrayOutputStream jsonOut = new ByteArrayOutputStream();
        ByteArrayOutputStream jsonErr = new ByteArrayOutputStream();
        int code = ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyDbPath.toString(),
                    "--chat-id", "101",
                    "--windows", "1",
                    "--turns-per-window", "2",
                    "--format", "json",
                    "--dry-run-prompts"
                },
                new PrintStream(jsonOut, true, StandardCharsets.UTF_8),
                new PrintStream(jsonErr, true, StandardCharsets.UTF_8));

        assertThat(code).isZero();
        assertThat(jsonErr.toString(StandardCharsets.UTF_8)).isEmpty();
        JsonNode reportJson = JSON_MAPPER.readTree(jsonOut.toString(StandardCharsets.UTF_8));
        JsonNode win = reportJson.path("windows").get(0);
        assertThat(win.path("pragmatics_source").asString()).isEqualTo("curated");
        assertThat(win.path("grounded_sticker_count").asInt()).isEqualTo(1);
        assertThat(win.path("tool_names").toString()).contains("send_sticker");
    }

    private static void createSampleDb(Path dbPath, Path envoyDbPath) throws Exception {
        long t0 = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE contacts (
                        chat_id INTEGER PRIMARY KEY,
                        username TEXT,
                        display_name TEXT
                    )
                    """);
            st.execute("""
                    CREATE TABLE messages (
                        chat_id INTEGER NOT NULL,
                        msg_id INTEGER NOT NULL,
                        is_outgoing INTEGER NOT NULL,
                        origin TEXT NOT NULL,
                        text TEXT,
                        timestamp INTEGER NOT NULL
                    )
                    """);
            st.execute("INSERT INTO contacts VALUES (101, 'alice', 'Alice')");
            st.execute("INSERT INTO contacts VALUES (102, 'bob', 'Bob')");
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO messages VALUES (?, ?, ?, ?, ?, ?)")) {
                insertMsg(ps, 101L, 1L, 0, "peer", "привет", t0);
                insertMsg(ps, 101L, 2L, 1, "human", "привет!", t0 + 20);
                insertMsg(ps, 101L, 3L, 0, "peer", "как дела?", t0 + 60);
                insertMsg(ps, 101L, 4L, 1, "human", "норм, ты как?", t0 + 90);
                insertMsg(ps, 102L, 1L, 0, "peer", "по работе", t0 + 100);
                insertMsg(ps, 102L, 2L, 1, "human", "ок", t0 + 120);
            }
        }

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE chat_settings (
                        chat_id INTEGER PRIMARY KEY,
                        tags_json TEXT NOT NULL,
                        mode_override TEXT
                    )
                    """);
            st.execute("INSERT INTO chat_settings VALUES (101, '[\"friend\"]', NULL)");
            st.execute("INSERT INTO chat_settings VALUES (102, '[\"client\"]', NULL)");
        }
    }

    @Test
    void replayHonorsResolvedStyleProfileLibraryAndOffWithEnvoyDb(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("messages.db");
        Path envoyDbPath = tempDir.resolve("envoy.db");
        long t0 = Instant.parse("2026-12-01T10:00:00Z").getEpochSecond();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE contacts (
                        chat_id INTEGER PRIMARY KEY,
                        username TEXT,
                        display_name TEXT
                    )
                    """);
            st.execute("""
                    CREATE TABLE messages (
                        chat_id INTEGER NOT NULL,
                        msg_id INTEGER NOT NULL,
                        is_outgoing INTEGER NOT NULL,
                        origin TEXT NOT NULL,
                        text TEXT,
                        timestamp INTEGER NOT NULL
                    )
                    """);
            st.execute("INSERT INTO contacts VALUES (101, 'alice', 'Alice'), (102, 'bob', 'Bob')");
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO messages VALUES (?, ?, ?, ?, ?, ?)")) {
                insertMsg(ps, 101L, 1L, 0, "peer", "hey", t0);
                insertMsg(ps, 101L, 2L, 1, "human", "hi!", t0 + 15);
                insertMsg(ps, 101L, 3L, 0, "peer", "lunch?", t0 + 30);
                insertMsg(ps, 101L, 4L, 1, "human", "down!", t0 + 45);
                insertMsg(ps, 102L, 1L, 0, "peer", "quote please", t0 + 60);
                insertMsg(ps, 102L, 2L, 1, "human", "sending shortly", t0 + 75);
                insertMsg(ps, 102L, 3L, 0, "peer", "thanks", t0 + 90);
                insertMsg(ps, 102L, 4L, 1, "human", "np", t0 + 105);
            }
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE chat_settings (chat_id INTEGER PRIMARY KEY, tags_json TEXT NOT NULL)");
            st.execute("""
                    CREATE TABLE policy_overrides (
                        scope_type TEXT NOT NULL,
                        scope_key TEXT NOT NULL,
                        field_path TEXT NOT NULL,
                        value_json TEXT NOT NULL,
                        updated_at TEXT NOT NULL,
                        updated_by TEXT NOT NULL,
                        PRIMARY KEY (scope_type, scope_key, field_path)
                    )
                    """);
            st.execute("""
                    CREATE TABLE style_library_profiles (
                        slug TEXT PRIMARY KEY,
                        name TEXT NOT NULL,
                        description TEXT NOT NULL DEFAULT '',
                        curated_json TEXT NOT NULL,
                        metrics_json TEXT,
                        pragmatics_json TEXT,
                        source_meta_json TEXT,
                        curated_model TEXT,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE chat_style_profiles (
                        chat_id INTEGER PRIMARY KEY,
                        curated_json TEXT,
                        metrics_json TEXT,
                        status TEXT NOT NULL,
                        source_sample_turns INTEGER NOT NULL DEFAULT 0,
                        source_latest_msg_id INTEGER,
                        curated_model TEXT,
                        curated_at TEXT,
                        pinned INTEGER NOT NULL DEFAULT 0,
                        updated_at TEXT NOT NULL
                    )
                    """);
            st.execute("INSERT INTO chat_settings VALUES (101, '[\"friend\"]'), (102, '[\"client\"]')");
            st.execute("""
                    INSERT INTO style_library_profiles VALUES (
                        'warm-lib',
                        'Warm Library',
                        '',
                        '{"pragmatic_notes":["Library voice note"],"excerpts":[],"top_emojis":[],"top_reactions":[]}',
                        NULL,
                        '{"stickers":[{"sticker_id":"stk_ok","sticker_set_name":"cats","sticker_emoji":"😸","animated":false,"owner_send_count":3,"when_to_use":"happy","tone":"warm","disabled":false},{"sticker_id":"stk_off","sticker_set_name":"cats","sticker_emoji":"🙈","animated":false,"owner_send_count":1,"when_to_use":"off","tone":"dry","disabled":true}],"emojis":[{"emoji":"✨","owner_send_count":3,"meaning_and_register":"enabled emoji","disabled":false},{"emoji":"💀","owner_send_count":1,"meaning_and_register":"disabled emoji","disabled":true}],"reactions":[]}',
                        '{"sample_size_turns":14}',
                        'manual',
                        '2026-12-01T00:00:00Z',
                        '2026-12-01T00:00:00Z'
                    )
                    """);
            st.execute("""
                    INSERT INTO chat_style_profiles VALUES (
                        102,
                        '{"pragmatic_notes":["SHOULD_BE_SUPPRESSED_BY_OFF"],"excerpts":[{"snippet_id":"s1","slot":"reply","why":"x","messages":[{"msg_id":1,"role":"peer","timestamp":1,"text":"hi"},{"msg_id":2,"role":"owner","timestamp":2,"text":"suppressed"}]}]}',
                        NULL, 'ready', 10, 2, 'm', '2026-12-01T00:00:00Z', 0, '2026-12-01T00:00:00Z'
                    )
                    """);
            st.execute("""
                    INSERT INTO policy_overrides VALUES
                    ('chat', '101', 'style_profile', '"library:warm-lib"', '2026-12-01T00:00:00Z', 'admin'),
                    ('chat', '102', 'style_profile', '"off"', '2026-12-01T00:00:00Z', 'admin')
                    """);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyDbPath.toString(),
                    "--windows", "10",
                    "--turns-per-window", "2",
                    "--format", "json",
                    "--dry-run-prompts"
                },
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));

        assertThat(code).isZero();
        assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
        JsonNode reportJson = JSON_MAPPER.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(reportJson.path("total_turns").asInt()).isEqualTo(4);
        JsonNode win101 = findFirstWindowForChat(reportJson.path("windows"), 101L);
        JsonNode win102 = findFirstWindowForChat(reportJson.path("windows"), 102L);
        assertThat(win101.path("style_profile_source").asString()).isEqualTo("library");
        assertThat(win101.path("pragmatics_source").asString()).isEqualTo("library");
        assertThat(win101.path("used_frozen_style_profile").asBoolean()).isTrue();
        assertThat(win101.path("grounded_sticker_count").asInt()).isEqualTo(1);
        assertThat(win101.path("tool_names").toString()).contains("send_sticker");

        assertThat(win102.path("style_profile_source").asString()).isEqualTo("cold_start_voice_notes");
        assertThat(win102.path("pragmatics_source").asString()).isEqualTo("none");
        assertThat(win102.path("used_frozen_style_profile").asBoolean()).isFalse();
        assertThat(win102.path("grounded_sticker_count").asInt()).isZero();
    }

    @Test
    void envoyDbConfigOverridesLayersOwnerProfileOverDiskFileInReplayEval() throws Exception {
        Path dbPath = tempDir.resolve("messages-op.db");
        Path envoyNoCfg = tempDir.resolve("envoy-no-cfg.db");
        Path envoyWithOverride = tempDir.resolve("envoy-op-override.db");
        Path diskOwnerProfile = tempDir.resolve("disk-owner-profile.md");
        Path appConfigPath = tempDir.resolve("app-op.yaml");

        createSampleDb(dbPath, envoyNoCfg);
        Files.copy(envoyNoCfg, envoyWithOverride);
        Files.writeString(diskOwnerProfile, "DISK_BASELINE_OWNER_LINE", StandardCharsets.UTF_8);
        Files.writeString(appConfigPath, """
                envoy:
                  llm:
                    default-provider: openrouter
                    providers:
                      openrouter:
                        preset: openrouter
                        base-url: ${EVAL_OPENROUTER_URL}
                        api-key: ${EVAL_OPENROUTER_KEY}
                        max-tokens: 256
                  runner:
                    owner-profile-path: %s
                """.formatted(diskOwnerProfile.toAbsolutePath()), StandardCharsets.UTF_8);

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyWithOverride.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE config_overrides (
                        config_key TEXT PRIMARY KEY,
                        value_text TEXT NOT NULL,
                        updated_at TEXT NOT NULL,
                        updated_by TEXT NOT NULL
                    )
                    """);
            st.execute("""
                    INSERT INTO config_overrides (config_key, value_text, updated_at, updated_by)
                    VALUES ('owner_profile', 'SQLITE_OVERRIDE_OWNER_LINE', '2026-12-14T00:00:00Z', 'admin')
                    """);
        }

        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-op",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "tool_calls": [{
                                        "id": "call_1",
                                        "type": "function",
                                        "function": {
                                          "name": "send_message",
                                          "arguments": "{\\"bubbles\\":[{\\"text\\":\\"ok\\"}]}"
                                        }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": {"prompt_tokens": 100, "completion_tokens": 5}
                                }
                                """)));

        Map<String, String> env = Map.of(
                "EVAL_OPENROUTER_URL", wireMock.baseUrl() + "/openrouter/v1",
                "EVAL_OPENROUTER_KEY", "test-key");

        // 1. Older envoy.db without config_overrides table falls back to disk baseline
        int codeNoCfg = ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyNoCfg.toString(),
                    "--app-config", appConfigPath.toString(),
                    "--chat-id", "101",
                    "--windows", "1",
                    "--turns-per-window", "1",
                    "--format", "json"
                },
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                env::get);
        assertThat(codeNoCfg).isZero();
        String reqNoCfg = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")))
                .getFirst().getBodyAsString();
        assertThat(reqNoCfg)
                .contains("DISK_BASELINE_OWNER_LINE")
                .doesNotContain("SQLITE_OVERRIDE_OWNER_LINE");

        // 2. envoy.db with config_overrides row layers over disk baseline
        wireMock.resetRequests();
        int codeOverride = ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyWithOverride.toString(),
                    "--app-config", appConfigPath.toString(),
                    "--chat-id", "101",
                    "--windows", "1",
                    "--turns-per-window", "1",
                    "--format", "json"
                },
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                env::get);
        assertThat(codeOverride).isZero();
        String reqOverride = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")))
                .getFirst().getBodyAsString();
        assertThat(reqOverride)
                .contains("SQLITE_OVERRIDE_OWNER_LINE")
                .doesNotContain("DISK_BASELINE_OWNER_LINE");

        // 3. Empty string "" override intentionally suppresses disk baseline
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyWithOverride.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("UPDATE config_overrides SET value_text = '' WHERE config_key = 'owner_profile'");
        }
        wireMock.resetRequests();
        int codeSuppressed = ReplayEvalCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyWithOverride.toString(),
                    "--app-config", appConfigPath.toString(),
                    "--chat-id", "101",
                    "--windows", "1",
                    "--turns-per-window", "1",
                    "--format", "json"
                },
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                env::get);
        assertThat(codeSuppressed).isZero();
        String reqSuppressed = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")))
                .getFirst().getBodyAsString();
        assertThat(reqSuppressed)
                .doesNotContain("DISK_BASELINE_OWNER_LINE")
                .doesNotContain("SQLITE_OVERRIDE_OWNER_LINE")
                .doesNotContain("## Owner Profile & Global Guidelines");
    }

    private static JsonNode findFirstWindowForChat(JsonNode windows, long chatId) {
        for (JsonNode window : windows) {
            if (window.path("chat_id").asLong() == chatId) {
                return window;
            }
        }
        throw new AssertionError("Missing window for chat_id=" + chatId);
    }

    private static void insertMsg(
            PreparedStatement ps, long chatId, long msgId, int outgoing, String origin, String text, long ts)
            throws Exception {
        ps.setLong(1, chatId);
        ps.setLong(2, msgId);
        ps.setInt(3, outgoing);
        ps.setString(4, origin);
        ps.setString(5, text);
        ps.setLong(6, ts);
        ps.executeUpdate();
    }
}
