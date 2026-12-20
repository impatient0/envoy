package com.impatient0.envoy.state;

import java.time.Instant;

public record HonchoWatermark(
        long chatId,
        String honchoPeerId,
        String honchoSessionId,
        long lastSyncedMsgId,
        Instant lastSyncedAt,
        Instant updatedAt,
        String peerConfigFingerprint) {}
