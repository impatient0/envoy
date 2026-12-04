package com.impatient0.envoy.runner;

/**
 * SPI executed inside a keyed per-{@code chat_id} virtual-thread actor for each settled/coalesced burst.
 */
@FunctionalInterface
public interface TurnHandler {

    void handle(DialogTurnContext context) throws InterruptedException;
}
