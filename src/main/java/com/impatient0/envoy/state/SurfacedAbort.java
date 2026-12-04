package com.impatient0.envoy.state;

import java.time.Instant;

public record SurfacedAbort(String jobId, long chatId, Instant surfacedAt) {}
