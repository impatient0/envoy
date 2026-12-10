package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

/**
 * Persisted row in {@code chat_pragmatics_profiles} storing LLM-curated per-chat sticker triggers,
 * emoji pragmatic register notes, reaction pragmatics triggers (V10), and curation lifecycle state
 * decoupled from {@code chat_style_profiles} (ADR 0013 §2, ADR 0015 §2).
 */
public record ChatPragmaticsProfile(
        long chatId,
        String stickersJson,
        String emojisJson,
        String reactionsJson,
        String status,
        int sourceSampleMsgs,
        Long sourceLatestMsgId,
        String curatedModel,
        Instant curatedAt,
        boolean pinned,
        Instant updatedAt) {

    @JdbiConstructor
    public ChatPragmaticsProfile {}

    public ChatPragmaticsProfile(
            long chatId,
            String stickersJson,
            String emojisJson,
            String status,
            int sourceSampleMsgs,
            Long sourceLatestMsgId,
            String curatedModel,
            Instant curatedAt,
            boolean pinned,
            Instant updatedAt) {
        this(
                chatId,
                stickersJson,
                emojisJson,
                null,
                status,
                sourceSampleMsgs,
                sourceLatestMsgId,
                curatedModel,
                curatedAt,
                pinned,
                updatedAt);
    }
}
