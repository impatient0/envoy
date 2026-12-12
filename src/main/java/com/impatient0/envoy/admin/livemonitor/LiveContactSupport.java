package com.impatient0.envoy.admin.livemonitor;

import com.impatient0.envoy.admin.livemonitor.dto.ConnectorLiveState;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared validation and connector read_chat metadata reconciliation helpers for the split
 * Live Contact Monitor services.
 */
final class LiveContactSupport {

    private static final Logger log = LoggerFactory.getLogger(LiveContactSupport.class);

    private LiveContactSupport() {}

    static void requirePositiveChatId(long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
    }

    static ConnectorActivityCache.CachedConnectorState reconcileReadChatMetadata(
            ContactSettingsService contactSettingsService,
            ConnectorActivityCache connectorActivityCache,
            long chatId,
            ReadChatResponse response,
            Instant callStartedAt,
            boolean reconcileHumanMessage) {
        if (reconcileHumanMessage && response.lastHumanMessageAt() != null) {
            // ADR 0006 §4: Reconcile factual last_human_message_at whenever /mcp/ro read_chat succeeds.
            contactSettingsService.reconcileHumanMessage(
                    chatId, Instant.ofEpochSecond(response.lastHumanMessageAt()));
        }
        // ADR 0010 §3: Authoritatively reconcile cache from read_chat, preserving any webhook
        // daemon_activity transition received after callStartedAt.
        return connectorActivityCache.reconcileFromReadChat(chatId, response, callStartedAt);
    }

    static ConnectorLiveState fetchConnectorLiveStateBestEffort(
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            ContactSettingsService contactSettingsService,
            ConnectorActivityCache connectorActivityCache,
            Clock clock,
            long chatId,
            boolean reconcileHumanMessage) {
        try {
            Instant callStartedAt = clock.instant();
            ReadChatResponse response = tgCadenceReadOnly.readChat(chatId, 1, null, null, null);
            if (response == null) {
                return ConnectorLiveState.unreachable("tg-cadence /mcp/ro read_chat returned null response");
            }
            ConnectorActivityCache.CachedConnectorState reconciled = reconcileReadChatMetadata(
                    contactSettingsService,
                    connectorActivityCache,
                    chatId,
                    response,
                    callStartedAt,
                    reconcileHumanMessage);
            return ConnectorLiveState.reachable(reconciled, clock.instant());
        } catch (TgCadenceToolException ex) {
            log.warn("Best-effort /mcp/ro read_chat failed for chat_id={}: {}", chatId, ex.getMessage());
            return ConnectorLiveState.unreachable(ex.getMessage());
        } catch (RuntimeException ex) {
            log.warn("Best-effort /mcp/ro read_chat failed for chat_id={}: {}", chatId, ex.getMessage());
            return ConnectorLiveState.unreachable(ex.getMessage());
        }
    }
}
