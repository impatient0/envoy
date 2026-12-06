package com.impatient0.envoy.pacing;

import com.impatient0.envoy.simulator.MessagesDbTraceReader.ContactTrace;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceDataset;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceMessage;
import com.impatient0.envoy.simulator.OfflinePacingSimulator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Segments per-chat chronological traces into conversation sessions delimited by {@code >= 1h} idle
 * gaps and excludes any session containing {@code >= 1} {@code origin == "daemon"} message as a whole
 * from both {@code F_hist} and {@code F_sim} (ADR 0008 §2).
 */
public final class PacingSessionCleaner {

    public static final long SESSION_IDLE_GAP_SEC = 3_600L;
    public static final long DEFAULT_HUMAN_REPLY_CAP_SEC = OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC;

    private static final Comparator<TraceMessage> CHRONOLOGICAL_ORDER =
            Comparator.comparingLong(TraceMessage::timestampSec).thenComparingLong(TraceMessage::msgId);

    public CleanedPacingDataset clean(TraceDataset dataset) {
        return clean(dataset, DEFAULT_HUMAN_REPLY_CAP_SEC);
    }

    public CleanedPacingDataset clean(TraceDataset dataset, long humanReplyCapSec) {
        Objects.requireNonNull(dataset, "dataset must not be null");
        if (humanReplyCapSec <= 0L) {
            throw new IllegalArgumentException("humanReplyCapSec must be positive");
        }

        List<ContactTrace> cleanedContacts = new ArrayList<>(dataset.contacts().size());
        List<Double> humanDelays = new ArrayList<>();
        List<SpanInterval> excludedIntervals = new ArrayList<>();
        int cleanHumanSessions = 0;
        int excludedDaemonSessions = 0;
        int chatsWithCleanHistory = 0;
        int chatsWithCleanReplyPairs = 0;
        int totalRawMessages = 0;
        int totalRetainedMessages = 0;
        long retainedMinTsMs = Long.MAX_VALUE;
        long retainedMaxTsMs = Long.MIN_VALUE;

        for (ContactTrace contact : dataset.contacts()) {
            List<TraceMessage> sorted = new ArrayList<>(contact.messages());
            sorted.sort(CHRONOLOGICAL_ORDER);
            totalRawMessages += sorted.size();

            List<TraceMessage> retainedMessages = new ArrayList<>();
            boolean chatHasReplyPair = false;

            List<List<TraceMessage>> sessions = segmentSessions(sorted);
            for (List<TraceMessage> session : sessions) {
                if (containsDaemonMessage(session)) {
                    excludedDaemonSessions++;
                    long startMs = session.getFirst().timestampSec() * 1000L;
                    long endMs = session.getLast().timestampSec() * 1000L;
                    if (endMs > startMs) {
                        excludedIntervals.add(new SpanInterval(startMs, endMs));
                    }
                    continue;
                }

                cleanHumanSessions++;
                retainedMessages.addAll(session);
                for (TraceMessage msg : session) {
                    long tsMs = msg.timestampSec() * 1000L;
                    if (tsMs < retainedMinTsMs) {
                        retainedMinTsMs = tsMs;
                    }
                    if (tsMs > retainedMaxTsMs) {
                        retainedMaxTsMs = tsMs;
                    }
                }

                // ADR 0008 §2: Extract authentic human reply pairs strictly within each retained session
                // (resetting pendingPeerTurn = false at every >=1h session boundary).
                boolean pendingPeerTurn = false;
                long lastPeerTs = 0L;
                for (TraceMessage msg : session) {
                    if (!msg.isOutgoing()) {
                        lastPeerTs = msg.timestampSec();
                        pendingPeerTurn = true;
                    } else if (pendingPeerTurn) {
                        if (msg.isAuthenticOwnerReply()) {
                            long delta = msg.timestampSec() - lastPeerTs;
                            if (delta >= 0L && delta <= humanReplyCapSec) {
                                humanDelays.add((double) delta);
                                chatHasReplyPair = true;
                            }
                        }
                        pendingPeerTurn = false;
                    }
                }
            }

            if (!retainedMessages.isEmpty()) {
                chatsWithCleanHistory++;
                totalRetainedMessages += retainedMessages.size();
            }
            if (chatHasReplyPair) {
                chatsWithCleanReplyPairs++;
            }

            cleanedContacts.add(new ContactTrace(
                    contact.chatId(),
                    contact.displayName(),
                    contact.tags(),
                    contact.modeOverride(),
                    retainedMessages));
        }

        List<SpanInterval> mergedExcluded = mergeIntervals(excludedIntervals);
        long excludedSpanMs = sumIntervals(mergedExcluded);

        double[] delaysArr = new double[humanDelays.size()];
        for (int i = 0; i < humanDelays.size(); i++) {
            delaysArr[i] = humanDelays.get(i);
        }

        TraceDataset cleanedDataset = new TraceDataset(
                cleanedContacts, totalRetainedMessages, dataset.policyOverrides());

        return new CleanedPacingDataset(
                cleanedDataset,
                delaysArr,
                cleanHumanSessions,
                excludedDaemonSessions,
                excludedSpanMs,
                mergedExcluded,
                retainedMinTsMs,
                retainedMaxTsMs,
                chatsWithCleanHistory,
                chatsWithCleanReplyPairs,
                totalRawMessages,
                totalRetainedMessages);
    }

    private static List<List<TraceMessage>> segmentSessions(List<TraceMessage> sorted) {
        if (sorted.isEmpty()) {
            return List.of();
        }
        List<List<TraceMessage>> sessions = new ArrayList<>();
        List<TraceMessage> current = new ArrayList<>();
        long prevTs = sorted.getFirst().timestampSec();
        for (TraceMessage msg : sorted) {
            if (!current.isEmpty() && (msg.timestampSec() - prevTs) >= SESSION_IDLE_GAP_SEC) {
                sessions.add(current);
                current = new ArrayList<>();
            }
            current.add(msg);
            prevTs = msg.timestampSec();
        }
        if (!current.isEmpty()) {
            sessions.add(current);
        }
        return sessions;
    }

    private static boolean containsDaemonMessage(List<TraceMessage> session) {
        for (TraceMessage msg : session) {
            String origin = msg.origin();
            if (origin != null && "daemon".equals(origin.strip().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    static List<SpanInterval> mergeIntervals(List<SpanInterval> intervals) {
        if (intervals == null || intervals.isEmpty()) {
            return List.of();
        }
        List<SpanInterval> sorted = new ArrayList<>();
        for (SpanInterval iv : intervals) {
            if (iv != null && iv.endMs() > iv.startMs()) {
                sorted.add(iv);
            }
        }
        if (sorted.isEmpty()) {
            return List.of();
        }
        sorted.sort(Comparator.comparingLong(SpanInterval::startMs).thenComparingLong(SpanInterval::endMs));
        List<SpanInterval> merged = new ArrayList<>();
        long curStart = sorted.getFirst().startMs();
        long curEnd = sorted.getFirst().endMs();
        for (int i = 1; i < sorted.size(); i++) {
            SpanInterval next = sorted.get(i);
            if (next.startMs() <= curEnd) {
                if (next.endMs() > curEnd) {
                    curEnd = next.endMs();
                }
            } else {
                merged.add(new SpanInterval(curStart, curEnd));
                curStart = next.startMs();
                curEnd = next.endMs();
            }
        }
        merged.add(new SpanInterval(curStart, curEnd));
        return List.copyOf(merged);
    }

    private static long sumIntervals(List<SpanInterval> merged) {
        long total = 0L;
        for (SpanInterval iv : merged) {
            total += (iv.endMs() - iv.startMs());
        }
        return total;
    }

    public record SpanInterval(long startMs, long endMs) {}

    public record CleanedPacingDataset(
            TraceDataset cleanedDataset,
            double[] humanReplyDelaysSec,
            int cleanHumanSessions,
            int excludedDaemonSessions,
            long excludedSpanMs,
            List<SpanInterval> excludedIntervalsMs,
            long retainedMinTsMs,
            long retainedMaxTsMs,
            int chatsWithCleanHistory,
            int chatsWithCleanReplyPairs,
            int totalRawMessages,
            int totalRetainedMessages) {

        public CleanedPacingDataset {
            Objects.requireNonNull(cleanedDataset, "cleanedDataset must not be null");
            humanReplyDelaysSec = humanReplyDelaysSec == null ? new double[0] : humanReplyDelaysSec;
            excludedIntervalsMs = excludedIntervalsMs == null ? List.of() : List.copyOf(excludedIntervalsMs);
        }

        /**
         * Returns the merged excluded daemon-session span that lies within the retained message window
         * {@code [retainedMinTsMs, retainedMaxTsMs]}, preventing boundary daemon sessions outside the
         * retained timeline from distorting {@code online_duty_cycle}.
         */
        public long interiorExcludedSpanMs() {
            if (excludedIntervalsMs.isEmpty() || retainedMinTsMs >= retainedMaxTsMs) {
                return 0L;
            }
            long total = 0L;
            for (SpanInterval iv : excludedIntervalsMs) {
                long start = Math.max(retainedMinTsMs, iv.startMs());
                long end = Math.min(retainedMaxTsMs, iv.endMs());
                if (end > start) {
                    total += (end - start);
                }
            }
            return total;
        }
    }
}
