package com.impatient0.envoy.llm;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Typed content parts inside an {@link LlmMessage}.
 */
public sealed interface LlmContentPart
        permits LlmContentPart.TextPart,
                LlmContentPart.ImagePart,
                LlmContentPart.AudioPart,
                LlmContentPart.ToolUsePart,
                LlmContentPart.ToolResultPart {

    record TextPart(String text) implements LlmContentPart {
        public TextPart {
            Objects.requireNonNull(text, "text must not be null");
        }
    }

    record ImagePart(String mimeType, String base64Data) implements LlmContentPart {
        public ImagePart {
            if (mimeType == null || mimeType.isBlank()) {
                throw new IllegalArgumentException("mimeType must not be blank");
            }
            if (base64Data == null || base64Data.isBlank()) {
                throw new IllegalArgumentException("base64Data must not be blank");
            }
            mimeType = mimeType.trim().toLowerCase(Locale.ROOT);
            base64Data = base64Data.trim();
        }
    }

    record AudioPart(String format, String base64Data) implements LlmContentPart {
        public AudioPart {
            if (format == null || format.isBlank()) {
                throw new IllegalArgumentException("format must not be blank");
            }
            if (base64Data == null || base64Data.isBlank()) {
                throw new IllegalArgumentException("base64Data must not be blank");
            }
            format = format.trim().toLowerCase(Locale.ROOT);
            base64Data = base64Data.trim();
        }
    }

    record ToolUsePart(
            String id,
            String name,
            Map<String, Object> input,
            String thoughtSignature,
            boolean synthetic)
            implements LlmContentPart {
        public ToolUsePart {
            Objects.requireNonNull(id, "id must not be null");
            Objects.requireNonNull(name, "name must not be null");
            input = input == null ? Map.of() : input;
            thoughtSignature = (thoughtSignature == null || thoughtSignature.isBlank()) ? null : thoughtSignature;
        }

        public ToolUsePart(String id, String name, Map<String, Object> input) {
            this(id, name, input, null, false);
        }

        public ToolUsePart(String id, String name, Map<String, Object> input, String thoughtSignature) {
            this(id, name, input, thoughtSignature, false);
        }
    }

    record ToolResultPart(String toolUseId, String toolName, String content, boolean isError)
            implements LlmContentPart {
        public ToolResultPart {
            Objects.requireNonNull(toolUseId, "toolUseId must not be null");
            Objects.requireNonNull(toolName, "toolName must not be null");
            content = content == null ? "" : content;
        }
    }
}
