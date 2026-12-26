package com.impatient0.envoy.runner;

import com.impatient0.envoy.runner.StyleProfileCuratorService.CurationOutcome;

public record PragmaticsCurationResult(
        long chatId,
        CurationOutcome outcome,
        boolean sessionEvicted,
        int visionSummariesAdded,
        String detail) {}
