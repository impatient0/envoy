package com.impatient0.envoy.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.runner.DialogToolCatalog;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Opt-in live wire-contract verification suite covering all 5 {@link LlmPreset} providers
 * (excluded from default offline {@code ./mvnw test}).
 *
 * <p>Credentials are read strictly from standard environment variables ({@code GEMINI_API_KEY},
 * {@code ANTHROPIC_API_KEY}, {@code OPENROUTER_API_KEY}, {@code MOONSHOT_API_KEY},
 * {@code AITUNNEL_API_KEY}) with optional {@code *_BASE_URL}, {@code ENVOY_LIVE_<PRESET>_MODEL},
 * and {@code ENVOY_LIVE_AUDIO_MODEL} overrides. Unconfigured presets are skipped cleanly via
 * JUnit 5 assumptions.
 */
@Tag("live")
class LlmLiveProviderContractTest {

    private static final int EXPECTED_TOOL_COUNT = 16;

    @ParameterizedTest(name = "{0}")
    @EnumSource(LlmPreset.class)
    void contract1DialogLifecycleThreeStep(LlmPreset preset) throws Exception {
        PresetEnv env = loadPresetEnvOrAssume(preset);
        LlmRouter router = buildRouterForPreset(preset, env);
        DialogToolCatalog catalog = new DialogToolCatalog();
        List<LlmToolDefinition> allTools = catalog.resolve(List.copyOf(catalog.toolNames()));
        assertThat(allTools).hasSize(EXPECTED_TOOL_COUNT);

        long chatId = 999001L;
        String stickySessionId = "live-contract-" + preset.configValue() + "-" + UUID.randomUUID();
        List<PromptBlock> systemBlocks = List.of(
                new PromptBlock(
                        "You are running an Envoy dialog wire-contract verification. "
                                + "Always obey the tool instruction in the latest <turn_state> block strictly.",
                        true),
                new PromptBlock("Contact profile: live contract test peer (Telegram ID 999001).", true));

        // Step 1 (Turn 1, Round 1): full 16-tool catalog, Block 1+2, [USER(history), USER(block4Suffix)].
        LlmMessage turn1History = LlmMessage.userText("[12:00] Peer: Hey, did you see my earlier message?");
        String step1Block4 = "<turn_state>turn=1, round=1</turn_state>\n"
                + "Call the read_chat tool right now with {\"limit\": 1}. Do not call any other tool.";
        LlmRequest step1Req = new LlmRequest(
                chatId,
                stickySessionId,
                env.model(),
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                allTools,
                systemBlocks,
                assembleMessages(List.of(turn1History), step1Block4),
                512);
        LlmResponse resp1 = router.complete(step1Req);
        logSummary("contract1-step1", preset, env.model(), resp1);

        assertThat(resp1.usage().totalInputTokens()).isPositive();
        assertThat(resp1.toolCalls()).isNotEmpty();
        assertThat(resp1.toolCalls()).extracting(LlmToolCall::name).contains("read_chat");

        // Step 2 (Turn 1, Round 2): ASSISTANT ToolUsePart (preserving thoughtSignature) + TOOL_RESULT + Block 4.
        LlmMessage step1Assistant = buildAssistantMessage(resp1);
        LlmMessage step1ToolResult = buildToolResultMessage(
                resp1.toolCalls(),
                "{\"ok\":true,\"messages\":[{\"msg_id\":101,\"sender\":\"peer\",\"text\":\"ping\"}]}");
        List<LlmMessage> round2History = List.of(turn1History, step1Assistant, step1ToolResult);
        String step2Block4 = "<turn_state>turn=1, round=2</turn_state>\n"
                + "Tool results received. Now call the noop tool with reason 'contract_step2'.";
        LlmRequest step2Req = new LlmRequest(
                chatId,
                stickySessionId,
                env.model(),
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                allTools,
                systemBlocks,
                assembleMessages(round2History, step2Block4),
                512);
        LlmResponse resp2 = router.complete(step2Req);
        logSummary("contract1-step2", preset, env.model(), resp2);

        assertThat(resp2.usage().totalInputTokens()).isPositive();

        // Step 3 (Turn 2): cross-turn CacheSession continuation after terminal tool with no synthetic assistant prose.
        List<LlmMessage> turn2History = new ArrayList<>(round2History);
        if (resp2.hasToolCalls()) {
            turn2History.add(buildAssistantMessage(resp2));
            turn2History.add(buildToolResultMessage(resp2.toolCalls(), "{\"status\":\"ok\"}"));
        }
        turn2History.add(LlmMessage.userText("[12:05] Peer: Actually never mind, talk later!"));
        String step3Block4 = "<turn_state>turn=2, round=1</turn_state>\n"
                + "Call the noop tool with reason 'contract_step3'.";
        LlmRequest step3Req = new LlmRequest(
                chatId,
                stickySessionId,
                env.model(),
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                allTools,
                systemBlocks,
                assembleMessages(turn2History, step3Block4),
                512);
        LlmResponse resp3 = router.complete(step3Req);
        logSummary("contract1-step3", preset, env.model(), resp3);

        assertThat(resp3.usage().totalInputTokens()).isPositive();
        assertThat(resp3.toolCalls()).isNotEmpty();
        assertThat(resp3.toolCalls()).extracting(LlmToolCall::name).contains("noop");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(LlmPreset.class)
    void contract4SyntheticMultiToolWriteBatch(LlmPreset preset) throws Exception {
        PresetEnv env = loadPresetEnvOrAssume(preset);
        LlmRouter router = buildRouterForPreset(preset, env);
        DialogToolCatalog catalog = new DialogToolCatalog();
        List<LlmToolDefinition> allTools = catalog.resolve(List.copyOf(catalog.toolNames()));
        assertThat(allTools).hasSize(EXPECTED_TOOL_COUNT);

        long chatId = 999005L;
        String stickySessionId = "live-contract-multitool-" + preset.configValue() + "-" + UUID.randomUUID();
        List<PromptBlock> systemBlocks = List.of(
                new PromptBlock(
                        "You are running an Envoy dialog wire-contract verification. "
                                + "Always obey the tool instruction in the latest <turn_state> block strictly.",
                        true),
                new PromptBlock("Contact profile: live contract test peer (Telegram ID 999005).", true));

        // ADR 0016 §5.1: verify synthetic multi-tool ASSISTANT batch ([send_reaction, send_message])
        // + matching TOOL_RESULT turn across all 5 provider wire adapters.
        LlmMessage priorPeer = LlmMessage.userText(
                "<conversation_history>\n[#101 11-30 12:00] peer: Check out this cafe I found!\n</conversation_history>");
        LlmMessage syntheticMultiToolAssistant = new LlmMessage(
                LlmMessage.Role.ASSISTANT,
                List.of(
                        new LlmContentPart.ToolUsePart(
                                "hist_init_0_0_101",
                                "send_reaction",
                                Map.of("msg_id", 101L, "emoji", "👍"),
                                null,
                                true),
                        new LlmContentPart.ToolUsePart(
                                "hist_init_0_1_102",
                                "send_message",
                                Map.of("bubbles", List.of(Map.of("text", "looks super cozy!"))),
                                null,
                                true)),
                false,
                null);
        LlmMessage syntheticMultiToolResult = new LlmMessage(
                LlmMessage.Role.TOOL_RESULT,
                List.of(
                        new LlmContentPart.ToolResultPart(
                                "hist_init_0_0_101", "send_reaction", "{\"status\":\"queued\"}", false),
                        new LlmContentPart.ToolResultPart(
                                "hist_init_0_1_102",
                                "send_message",
                                "{\"status\":\"queued\",\"msg_ids\":[102]}",
                                false)),
                false,
                null);
        LlmMessage followUpPeer = LlmMessage.userText(
                "<new_messages>\n[#103 11-30 12:01] peer: Want to go at 5?\n</new_messages>");

        String block4 = "<turn_state>\nturn=1, round=1\n</turn_state>\n"
                + "Call the noop tool right now with reason 'synthetic_multitool_ok'. Do not call any other tool.";
        LlmRequest request = new LlmRequest(
                chatId,
                stickySessionId,
                env.model(),
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                allTools,
                systemBlocks,
                assembleMessages(
                        List.of(priorPeer, syntheticMultiToolAssistant, syntheticMultiToolResult, followUpPeer),
                        block4),
                512);
        LlmResponse resp = router.complete(request);
        logSummary("contract4-synthetic-multitool", preset, env.model(), resp);

        assertThat(resp.usage().totalInputTokens()).isPositive();
        assertThat(resp.toolCalls()).isNotEmpty();
        assertThat(resp.toolCalls()).extracting(LlmToolCall::name).contains("noop");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(LlmPreset.class)
    void contract2TightBudgetNoneReasoning(LlmPreset preset) throws Exception {
        PresetEnv env = loadPresetEnvOrAssume(preset);
        LlmRouter router = buildRouterForPreset(preset, env);

        LlmRequest request = new LlmRequest(
                999002L,
                "live-contract-none-" + preset.configValue() + "-" + UUID.randomUUID(),
                env.model(),
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock(
                        "You are a terse text classifier. Reply with one word only: URGENT or NORMAL.",
                        false)),
                List.of(LlmMessage.userText("Message: 'No rush at all, catch up whenever you are free next week.'")),
                128);
        LlmResponse resp = router.complete(request);
        logSummary("contract2-none-reasoning", preset, env.model(), resp);

        assertThat(resp.textContent()).isNotBlank();
        assertThat(resp.usage().totalInputTokens()).isPositive();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(LlmPreset.class)
    void contract3VisionImagePart(LlmPreset preset) throws Exception {
        PresetEnv env = loadPresetEnvOrAssume(preset);
        LlmRouter router = buildRouterForPreset(preset, env);
        String pngBase64 = createTinyPngBase64();

        LlmMessage userWithImage = new LlmMessage(
                LlmMessage.Role.USER,
                List.of(
                        new LlmContentPart.TextPart("What dominant color is this solid image? Reply in 1-3 words."),
                        new LlmContentPart.ImagePart("image/png", pngBase64)),
                false,
                null);
        LlmRequest request = new LlmRequest(
                999003L,
                "live-contract-vision-" + preset.configValue() + "-" + UUID.randomUUID(),
                env.model(),
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                List.of(),
                List.of(),
                List.of(userWithImage),
                128);
        LlmResponse resp = router.complete(request);
        logSummary("contract3-vision", preset, env.model(), resp);

        assertThat(resp.textContent()).isNotBlank();
        assertThat(resp.usage().totalInputTokens()).isPositive();
    }

    @Test
    void contract3AudioPartGoogle() throws Exception {
        PresetEnv googleEnv = loadPresetEnvOrAssume(LlmPreset.GOOGLE);
        String overrideAudioModel = System.getenv("ENVOY_LIVE_AUDIO_MODEL");
        String targetModel = googleEnv.model();
        if (overrideAudioModel != null && !overrideAudioModel.isBlank()) {
            String trimmed = overrideAudioModel.trim();
            int colonIdx = trimmed.indexOf(':');
            if (colonIdx < 0) {
                targetModel = trimmed;
            } else if (trimmed.regionMatches(true, 0, "google:", 0, "google:".length())) {
                targetModel = trimmed.substring(colonIdx + 1).trim();
            }
        }

        LlmRouter router = buildRouterForPreset(LlmPreset.GOOGLE, googleEnv);
        LlmResponse resp = executeAudioSmoke(router, targetModel, "live-contract-audio-google");
        logSummary("contract3-audio", LlmPreset.GOOGLE, targetModel, resp);

        assertThat(resp.usage().totalInputTokens()).isPositive();
    }

    @Test
    void contract3AudioPartOptionalPrefixedModel() throws Exception {
        String overrideAudioModel = System.getenv("ENVOY_LIVE_AUDIO_MODEL");
        assumeTrue(
                overrideAudioModel != null && !overrideAudioModel.isBlank() && overrideAudioModel.contains(":"),
                "Skipping optional prefixed ENVOY_LIVE_AUDIO_MODEL test: unset or unprefixed");

        String trimmed = overrideAudioModel.trim();
        int colonIdx = trimmed.indexOf(':');
        assumeTrue(colonIdx > 0 && colonIdx < trimmed.length() - 1, "Invalid ENVOY_LIVE_AUDIO_MODEL prefix");

        LlmPreset preset = LlmPreset.fromString(trimmed.substring(0, colonIdx));
        assumeTrue(preset != LlmPreset.GOOGLE, "Google audio model is already exercised by contract3AudioPartGoogle");
        assumeTrue(
                preset != LlmPreset.ANTHROPIC,
                "AnthropicMessagesLlmClient intentionally rejects AudioPart");

        PresetEnv env = loadPresetEnvOrAssume(preset);
        String targetModel = trimmed.substring(colonIdx + 1).trim();
        LlmRouter router = buildRouterForPreset(preset, env);
        LlmResponse resp = executeAudioSmoke(router, targetModel, "live-contract-audio-" + preset.configValue());
        logSummary("contract3-audio-optional", preset, targetModel, resp);

        assertThat(resp.usage().totalInputTokens()).isPositive();
    }

    private static LlmResponse executeAudioSmoke(LlmRouter router, String model, String sessionPrefix)
            throws InterruptedException {
        String wavBase64 = createTinyWavBase64();
        LlmMessage userWithAudio = new LlmMessage(
                LlmMessage.Role.USER,
                List.of(
                        new LlmContentPart.TextPart("Is this audio clip a steady tone or speech? Reply in 1-3 words."),
                        new LlmContentPart.AudioPart("wav", wavBase64)),
                false,
                null);
        LlmRequest request = new LlmRequest(
                999004L,
                sessionPrefix + "-" + UUID.randomUUID(),
                model,
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                List.of(),
                List.of(),
                List.of(userWithAudio),
                128);
        return router.complete(request);
    }

    private static List<LlmMessage> assembleMessages(List<LlmMessage> block3History, String block4Suffix) {
        List<LlmMessage> messages = new ArrayList<>(block3History.size() + 1);
        for (int i = 0; i < block3History.size(); i++) {
            messages.add(block3History.get(i).withCacheBreakpoint(i == block3History.size() - 1));
        }
        messages.add(LlmMessage.userText(block4Suffix));
        return messages;
    }

    private static LlmMessage buildAssistantMessage(LlmResponse response) {
        List<LlmContentPart> parts = new ArrayList<>();
        if (response.textContent() != null && !response.textContent().isBlank()) {
            parts.add(new LlmContentPart.TextPart(response.textContent()));
        }
        for (LlmToolCall call : response.toolCalls()) {
            parts.add(new LlmContentPart.ToolUsePart(
                    call.id(), call.name(), call.arguments(), call.thoughtSignature()));
        }
        return new LlmMessage(LlmMessage.Role.ASSISTANT, parts, false, response.reasoningContent());
    }

    private static LlmMessage buildToolResultMessage(List<LlmToolCall> toolCalls, String jsonContent) {
        List<LlmContentPart> results = new ArrayList<>(toolCalls.size());
        for (LlmToolCall call : toolCalls) {
            results.add(new LlmContentPart.ToolResultPart(call.id(), call.name(), jsonContent, false));
        }
        return new LlmMessage(LlmMessage.Role.TOOL_RESULT, results, false, null);
    }

    private static PresetEnv loadPresetEnvOrAssume(LlmPreset preset) {
        String apiKeyEnv = apiKeyEnvVar(preset);
        String apiKey = System.getenv(apiKeyEnv);
        assumeTrue(
                apiKey != null && !apiKey.isBlank(),
                () -> "Skipping " + preset + ": set " + apiKeyEnv + " to run live provider contract tests");

        String baseUrl = System.getenv(baseUrlEnvVar(preset));
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = defaultBaseUrl(preset);
        }

        String model = System.getenv(modelEnvVar(preset));
        if (model == null || model.isBlank()) {
            model = defaultModel(preset);
        }
        return new PresetEnv(apiKey.trim(), baseUrl.trim(), model.trim());
    }

    private static LlmRouter buildRouterForPreset(LlmPreset preset, PresetEnv env) {
        LlmProperties props = new LlmProperties();
        props.setDefaultProvider(preset.configValue());
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(preset);
        cfg.setBaseUrl(env.baseUrl());
        cfg.setApiKey(env.apiKey());
        cfg.setMaxTokens(2048);
        if (preset == LlmPreset.OPENROUTER) {
            cfg.setAppTitle("Envoy");
        }
        props.getProviders().put(preset.configValue(), cfg);

        JsonMapper mapper = LlmConfiguration.deterministicJsonMapper();
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        return new LlmRouter(
                props,
                new OpenAiCompletionsLlmClient(httpClient, mapper, Duration.ofSeconds(60)),
                new AnthropicMessagesLlmClient(httpClient, mapper, Duration.ofSeconds(60)),
                new GoogleGeminiLlmClient(httpClient, mapper, Duration.ofSeconds(60)));
    }

    private static void logSummary(String stage, LlmPreset preset, String model, LlmResponse resp) {
        System.out.printf(
                "[LIVE-CONTRACT] stage=%s preset=%s model=%s total_input=%d uncached_input=%d output=%d cache_create=%d cache_read=%d reasoning_tokens=%d latency_ms=%d tools=%s%n",
                stage,
                preset.configValue(),
                model,
                resp.usage().totalInputTokens(),
                resp.usage().inputTokens(),
                resp.usage().outputTokens(),
                resp.usage().cacheCreationInputTokens(),
                resp.usage().cacheReadInputTokens(),
                resp.usage().reasoningTokens(),
                resp.latencyMs(),
                resp.toolCalls().stream().map(LlmToolCall::name).toList());
    }

    private static String apiKeyEnvVar(LlmPreset preset) {
        return switch (preset) {
            case GOOGLE -> "GEMINI_API_KEY";
            case ANTHROPIC -> "ANTHROPIC_API_KEY";
            case OPENROUTER -> "OPENROUTER_API_KEY";
            case MOONSHOT -> "MOONSHOT_API_KEY";
            case AITUNNEL -> "AITUNNEL_API_KEY";
        };
    }

    private static String baseUrlEnvVar(LlmPreset preset) {
        return switch (preset) {
            case GOOGLE -> "GOOGLE_GEMINI_BASE_URL";
            case ANTHROPIC -> "ANTHROPIC_BASE_URL";
            case OPENROUTER -> "OPENROUTER_BASE_URL";
            case MOONSHOT -> "MOONSHOT_BASE_URL";
            case AITUNNEL -> "AITUNNEL_BASE_URL";
        };
    }

    private static String modelEnvVar(LlmPreset preset) {
        return switch (preset) {
            case GOOGLE -> "ENVOY_LIVE_GOOGLE_MODEL";
            case ANTHROPIC -> "ENVOY_LIVE_ANTHROPIC_MODEL";
            case OPENROUTER -> "ENVOY_LIVE_OPENROUTER_MODEL";
            case MOONSHOT -> "ENVOY_LIVE_MOONSHOT_MODEL";
            case AITUNNEL -> "ENVOY_LIVE_AITUNNEL_MODEL";
        };
    }

    private static String defaultBaseUrl(LlmPreset preset) {
        return switch (preset) {
            case GOOGLE -> "https://generativelanguage.googleapis.com/v1beta";
            case ANTHROPIC -> "https://api.anthropic.com";
            case OPENROUTER -> "https://openrouter.ai/api/v1";
            case MOONSHOT -> "https://api.moonshot.ai/v1";
            case AITUNNEL -> "https://api.aitunnel.ru/v1";
        };
    }

    private static String defaultModel(LlmPreset preset) {
        return switch (preset) {
            case GOOGLE -> "gemini-3-flash-preview";
            case ANTHROPIC -> "claude-haiku-4-5";
            case OPENROUTER -> "google/gemini-3-flash-preview";
            case MOONSHOT -> "kimi-k2.5";
            case AITUNNEL -> "google/gemini-3-flash-preview";
        };
    }

    /**
     * Generates a valid 32x32 solid crimson RGB PNG entirely in memory without AWT/desktop dependencies.
     */
    private static String createTinyPngBase64() throws IOException {
        int width = 32;
        int height = 32;
        ByteArrayOutputStream rawScanlines = new ByteArrayOutputStream(height * (1 + width * 3));
        for (int y = 0; y < height; y++) {
            rawScanlines.write(0); // Filter type: None
            for (int x = 0; x < width; x++) {
                rawScanlines.write(200);
                rawScanlines.write(40);
                rawScanlines.write(40);
            }
        }
        ByteArrayOutputStream compressedIdat = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(compressedIdat)) {
            deflater.write(rawScanlines.toByteArray());
        }

        ByteBuffer ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN);
        ihdr.putInt(width);
        ihdr.putInt(height);
        ihdr.put((byte) 8); // Bit depth
        ihdr.put((byte) 2); // Color type: RGB
        ihdr.put((byte) 0); // Compression
        ihdr.put((byte) 0); // Filter
        ihdr.put((byte) 0); // Interlace

        ByteArrayOutputStream png = new ByteArrayOutputStream();
        png.write(new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
        writePngChunk(png, "IHDR", ihdr.array());
        writePngChunk(png, "IDAT", compressedIdat.toByteArray());
        writePngChunk(png, "IEND", new byte[0]);
        return Base64.getEncoder().encodeToString(png.toByteArray());
    }

    private static void writePngChunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
        byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        ByteBuffer lenBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.length);
        out.write(lenBuf.array());
        out.write(typeBytes);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        ByteBuffer crcBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt((int) crc.getValue());
        out.write(crcBuf.array());
    }

    /**
     * Generates a valid 0.25s 8kHz 16-bit mono PCM WAV containing a 440Hz tone.
     */
    private static String createTinyWavBase64() {
        int sampleRate = 8000;
        int channels = 1;
        int bitsPerSample = 16;
        int numSamples = 2000;
        int bytesPerSample = channels * (bitsPerSample / 8);
        int dataSize = numSamples * bytesPerSample;

        ByteBuffer wav = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        wav.putInt(36 + dataSize);
        wav.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        wav.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        wav.putInt(16); // PCM subchunk size
        wav.putShort((short) 1); // PCM format
        wav.putShort((short) channels);
        wav.putInt(sampleRate);
        wav.putInt(sampleRate * bytesPerSample);
        wav.putShort((short) bytesPerSample);
        wav.putShort((short) bitsPerSample);
        wav.put("data".getBytes(StandardCharsets.US_ASCII));
        wav.putInt(dataSize);
        for (int i = 0; i < numSamples; i++) {
            short sample = (short) (Math.sin(2.0 * Math.PI * 440.0 * i / sampleRate) * 8000);
            wav.putShort(sample);
        }
        return Base64.getEncoder().encodeToString(wav.array());
    }

    private record PresetEnv(String apiKey, String baseUrl, String model) {}
}
