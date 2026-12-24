package com.impatient0.envoy.eval.alignment;

import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.llm.PromptBlock;
import com.impatient0.envoy.policy.ReasoningEffort;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Utility caller executing JSON-in-text LLM completions with {@code cacheTtl = null} (ADR 0021)
 * and a single schema-repair retry (ADR 0023 §3–§4).
 */
final class JsonResponseRepair {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);

    private JsonResponseRepair() {}

    @FunctionalInterface
    interface Validator<T> {
        T parseAndValidate(JsonNode root) throws ValidationException;
    }

    static final class ValidationException extends Exception {
        ValidationException(String message) {
            super(message);
        }
    }

    record CallResult<T>(
            T value,
            String rawText,
            LlmUsage usage,
            long latencyMs,
            boolean repaired) {}

    static <T> CallResult<T> completeWithRepair(
            LlmRouter llmRouter,
            JsonMapper jsonMapper,
            long chatId,
            String stickyPrefix,
            String model,
            ReasoningEffort reasoningEffort,
            String systemPrompt,
            String userPrompt,
            int maxTokens,
            Validator<T> validator)
            throws InterruptedException {
        Objects.requireNonNull(llmRouter, "llmRouter must not be null");
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        Objects.requireNonNull(validator, "validator must not be null");

        // ADR 0021, ADR 0023 §3–§4: cacheTtl = null explicitly disables prompt caching on one-shot eval callers.
        LlmRequest initialReq = new LlmRequest(
                chatId,
                stickyPrefix + ":attempt1",
                model,
                null,
                reasoningEffort,
                List.of(),
                List.of(new PromptBlock(systemPrompt, false)),
                List.of(LlmMessage.userText(userPrompt)),
                maxTokens,
                DEFAULT_TIMEOUT);

        LlmResponse first = llmRouter.complete(initialReq);
        LlmUsage totalUsage = first.usage();
        long totalLatency = first.latencyMs();
        String firstText = first.textContent() == null ? "" : first.textContent();

        String firstError;
        try {
            JsonNode root = parseJsonLenient(firstText, jsonMapper);
            T parsed = validator.parseAndValidate(root);
            return new CallResult<>(parsed, firstText, totalUsage, totalLatency, false);
        } catch (ValidationException ex) {
            firstError = ex.getMessage();
        }

        // Single schema-repair retry.
        String repairPrompt = """
                Your previous response did not match the required JSON schema.
                Validation error: %s

                Previous response:
                %s

                Return ONLY a single valid JSON object matching the schema described in the system prompt, with zero markdown fences or extra commentary.
                """.formatted(firstError, firstText);

        LlmRequest repairReq = new LlmRequest(
                chatId,
                stickyPrefix + ":repair",
                model,
                null,
                reasoningEffort,
                List.of(),
                List.of(new PromptBlock(systemPrompt, false)),
                List.of(LlmMessage.userText(userPrompt), LlmMessage.assistantText(firstText), LlmMessage.userText(repairPrompt)),
                maxTokens,
                DEFAULT_TIMEOUT);

        LlmResponse second = llmRouter.complete(repairReq);
        totalUsage = totalUsage.plus(second.usage());
        totalLatency += second.latencyMs();
        String secondText = second.textContent() == null ? "" : second.textContent();

        try {
            JsonNode root = parseJsonLenient(secondText, jsonMapper);
            T parsed = validator.parseAndValidate(root);
            return new CallResult<>(parsed, secondText, totalUsage, totalLatency, true);
        } catch (ValidationException ex) {
            throw new IllegalStateException(
                    "LLM JSON response failed validation after 1 repair retry (" + stickyPrefix + "): "
                            + ex.getMessage() + " | raw=" + truncate(secondText, 400),
                    ex);
        }
    }

    static JsonNode parseJsonLenient(String raw, JsonMapper jsonMapper) throws ValidationException {
        if (raw == null || raw.isBlank()) {
            throw new ValidationException("Empty response text");
        }
        String candidate = stripCodeFences(raw.strip());
        try {
            JsonNode parsed = jsonMapper.readTree(candidate);
            if (parsed != null && parsed.isObject()) {
                return parsed;
            }
        } catch (Exception ignored) {
            // Fall through to outermost brace extraction.
        }

        int firstBrace = candidate.indexOf('{');
        int lastBrace = candidate.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            String sliced = candidate.substring(firstBrace, lastBrace + 1);
            try {
                JsonNode parsed = jsonMapper.readTree(sliced);
                if (parsed != null && parsed.isObject()) {
                    return parsed;
                }
            } catch (Exception ex) {
                throw new ValidationException("Malformed JSON object: " + ex.getMessage());
            }
        }
        throw new ValidationException("Response did not contain a valid JSON object");
    }

    private static String stripCodeFences(String text) {
        if (!text.startsWith("```")) {
            return text;
        }
        int firstNewline = text.indexOf('\n');
        if (firstNewline < 0) {
            return text;
        }
        String inner = text.substring(firstNewline + 1);
        int closing = inner.lastIndexOf("```");
        if (closing >= 0) {
            inner = inner.substring(0, closing);
        }
        return inner.strip();
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "...";
    }
}
