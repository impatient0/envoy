package com.impatient0.envoy.runner;

import com.impatient0.envoy.mcp.DialogClient;

/**
 * SPI handling Mode 1 Silent Escalation and Mode 2 Soft-Stall Escalation ({@code send_message} drain + Envoy pause + {@code cancel_outbound_jobs} + Hermes webhook; ADR 0004 §4, ADR 0006 §4).
 * M2.1 provides a Silent Escalation baseline; M3.1 plugs in full Mode 2 job draining and Hermes V2 webhook delivery.
 */
@FunctionalInterface
public interface EscalationHandler {

    void handle(EscalationRequest request, DialogClient dialogClient) throws InterruptedException;
}
