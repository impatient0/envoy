package com.impatient0.envoy.runner;

import com.impatient0.envoy.mcp.DialogClient;

/**
 * Functional seam for opening a single-chat {@link DialogClient} per turn.
 */
@FunctionalInterface
public interface DialogClientOpener {

    DialogClient open(String dialogMcpUrl, String dialogMcpToken);
}
