package com.impatient0.envoy.runner;

import com.impatient0.envoy.mcp.OutboundBubble;
import java.util.List;

/**
 * Validated, canonicalized outbound write tool invocation used by {@link DialogWriteBatchEngine}
 * for hybrid prefix pre-validation and strict-prefix deduplication across retry rounds (ADR 0016 §2).
 */
public sealed interface ValidatedWriteSpec {

    String toolName();

    String canonicalArgsKey();

    record SendMessage(String canonicalArgsKey, List<OutboundBubble> bubbles, Boolean requestedMarkRead)
            implements ValidatedWriteSpec {
        @Override
        public String toolName() {
            return "send_message";
        }
    }

    record SendReaction(String canonicalArgsKey, long msgId, String emoji, Boolean requestedMarkRead)
            implements ValidatedWriteSpec {
        @Override
        public String toolName() {
            return "send_reaction";
        }
    }

    record SendSticker(String canonicalArgsKey, String stickerId, Long replyToMsgId, Boolean requestedMarkRead)
            implements ValidatedWriteSpec {
        @Override
        public String toolName() {
            return "send_sticker";
        }
    }

    record EditMessage(String canonicalArgsKey, long msgId, String text) implements ValidatedWriteSpec {
        @Override
        public String toolName() {
            return "edit_message";
        }
    }

    record DeleteMessage(String canonicalArgsKey, long msgId) implements ValidatedWriteSpec {
        @Override
        public String toolName() {
            return "delete_message";
        }
    }

    record MarkAsRead(String canonicalArgsKey, long upToMsgId) implements ValidatedWriteSpec {
        @Override
        public String toolName() {
            return "mark_as_read";
        }
    }
}
