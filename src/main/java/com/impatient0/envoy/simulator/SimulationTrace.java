package com.impatient0.envoy.simulator;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

/**
 * Per-event deterministic timeline trace exported by {@link OfflinePacingSimulator} (ADR 0005 §5).
 * Deliberately excludes plaintext message bodies so exported traces remain safe to plot and archive.
 */
public record SimulationTrace(
        @JsonProperty("db_path") String dbPath,
        @JsonProperty("policies_path") String policiesPath,
        @JsonProperty("timezone") String timezone,
        @JsonProperty("seed") long seed,
        @JsonProperty("llm_latency_sec") double llmLatencySec,
        @JsonProperty("focus_half_life_sec") double focusHalfLifeSec,
        @JsonProperty("default_patience") double defaultPatience,
        @JsonProperty("observation_start_ms") long observationStartMs,
        @JsonProperty("observation_end_ms") long observationEndMs,
        @JsonProperty("contacts") List<ContactInfo> contacts,
        @JsonProperty("scenarios") List<ScenarioTrace> scenarios) {

    public SimulationTrace {
        contacts = contacts == null ? List.of() : List.copyOf(contacts);
        scenarios = scenarios == null ? List.of() : List.copyOf(scenarios);
    }

    public String formatJson(JsonMapper mapper) {
        Objects.requireNonNull(mapper, "mapper must not be null");
        return mapper.writeValueAsString(this);
    }

    public record ContactInfo(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("profile") String profile,
            @JsonProperty("tags") List<String> tags,
            @JsonProperty("early_read_before_llm") String earlyReadBeforeLlm,
            @JsonProperty("availability_windows") List<String> availabilityWindows,
            @JsonProperty("peer_messages") List<PeerMessagePoint> peerMessages,
            @JsonProperty("human_replies") List<HumanReplyPoint> humanReplies) {

        public ContactInfo {
            tags = tags == null ? List.of() : List.copyOf(tags);
            availabilityWindows = availabilityWindows == null ? List.of() : List.copyOf(availabilityWindows);
            peerMessages = peerMessages == null ? List.of() : List.copyOf(peerMessages);
            humanReplies = humanReplies == null ? List.of() : List.copyOf(humanReplies);
        }
    }

    public record PeerMessagePoint(
            @JsonProperty("msg_id") long msgId,
            @JsonProperty("ts_ms") long tsMs,
            @JsonProperty("char_len") int charLen) {}

    public record HumanReplyPoint(
            @JsonProperty("peer_ts_ms") long peerTsMs,
            @JsonProperty("reply_ts_ms") long replyTsMs,
            @JsonProperty("delay_sec") double delaySec,
            @JsonProperty("origin") String origin) {}

    public record ScenarioTrace(
            @JsonProperty("label") String label,
            @JsonProperty("simulated_turns") int simulatedTurns,
            @JsonProperty("online_duty_cycle") double onlineDutyCycle,
            @JsonProperty("chats") List<ChatTrace> chats) {

        public ScenarioTrace {
            chats = chats == null ? List.of() : List.copyOf(chats);
        }
    }

    public record ChatTrace(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("profile") String profile,
            @JsonProperty("turns") List<TurnTrace> turns,
            @JsonProperty("focus_knots") List<FocusKnot> focusKnots,
            @JsonProperty("in_chat_intervals") List<TimeInterval> inChatIntervals,
            @JsonProperty("online_intervals") List<TimeInterval> onlineIntervals) {

        public ChatTrace {
            turns = turns == null ? List.of() : List.copyOf(turns);
            focusKnots = focusKnots == null ? List.of() : List.copyOf(focusKnots);
            inChatIntervals = inChatIntervals == null ? List.of() : List.copyOf(inChatIntervals);
            onlineIntervals = onlineIntervals == null ? List.of() : List.copyOf(onlineIntervals);
        }
    }

    public record TurnTrace(
            @JsonProperty("turn_index") int turnIndex,
            @JsonProperty("burst_msg_count") int burstMsgCount,
            @JsonProperty("unread_chars") int unreadChars,
            @JsonProperty("outgoing_bubble_count") int outgoingBubbleCount,
            @JsonProperty("first_arrival_ms") long firstArrivalMs,
            @JsonProperty("last_arrival_ms") long lastArrivalMs,
            @JsonProperty("burst_settled_ms") long burstSettledMs,
            @JsonProperty("wake_planned_ms") long wakePlannedMs,
            @JsonProperty("turn_start_ms") long turnStartMs,
            @JsonProperty("pickup_delay_sec") double pickupDelaySec,
            @JsonProperty("quiet_hours_clamped") boolean quietHoursClamped,
            @JsonProperty("daemon_in_chat_at_settle") boolean daemonInChatAtSettle,
            @JsonProperty("daemon_in_chat_at_turn_start") boolean daemonInChatAtTurnStart,
            @JsonProperty("early_read") boolean earlyRead,
            @JsonProperty("read_at_ms") long readAtMs,
            @JsonProperty("llm_done_at_ms") long llmDoneAtMs,
            @JsonProperty("typing_start_at_ms") long typingStartAtMs,
            @JsonProperty("first_reply_at_ms") long firstReplyAtMs,
            @JsonProperty("send_complete_at_ms") long sendCompleteAtMs,
            @JsonProperty("focus_before_settle") double focusBeforeSettle,
            @JsonProperty("focus_at_settle") double focusAtSettle,
            @JsonProperty("focus_at_turn_start") double focusAtTurnStart,
            @JsonProperty("focus_after_send") double focusAfterSend,
            @JsonProperty("dwell_level") String dwellLevel,
            @JsonProperty("dwell_boost") double dwellBoost,
            @JsonProperty("patience_level") String patienceLevel,
            @JsonProperty("patience_value") double patienceValue,
            @JsonProperty("hold_in_chat_sec") double holdInChatSec,
            @JsonProperty("viewport_open_until_ms") long viewportOpenUntilMs,
            @JsonProperty("offline_delay_sec") double offlineDelaySec,
            @JsonProperty("online_start_ms") long onlineStartMs,
            @JsonProperty("online_end_ms") long onlineEndMs,
            @JsonProperty("time_to_read_sec") double timeToReadSec,
            @JsonProperty("time_to_first_reply_sec") double timeToFirstReplySec,
            @JsonProperty("regime") String regime) {}

    public record FocusKnot(
            @JsonProperty("ts_ms") long tsMs,
            @JsonProperty("focus_before") double focusBefore,
            @JsonProperty("focus_after") double focusAfter,
            @JsonProperty("event") String event) {}

    public record TimeInterval(
            @JsonProperty("start_ms") long startMs,
            @JsonProperty("end_ms") long endMs) {}
}
