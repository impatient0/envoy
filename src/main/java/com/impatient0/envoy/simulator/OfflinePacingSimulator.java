package com.impatient0.envoy.simulator;

import com.impatient0.envoy.policy.AvailabilityWindow;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.EarlyReadMode;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.ContactTrace;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceDataset;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceMessage;
import com.impatient0.envoy.simulator.SimulationReport.ProfileMetrics;
import com.impatient0.envoy.simulator.SimulationReport.QuantileStats;
import com.impatient0.envoy.simulator.SimulationReport.ScenarioResult;
import com.impatient0.envoy.simulator.SimulationTrace.ChatTrace;
import com.impatient0.envoy.simulator.SimulationTrace.ContactInfo;
import com.impatient0.envoy.simulator.SimulationTrace.FocusKnot;
import com.impatient0.envoy.simulator.SimulationTrace.HumanReplyPoint;
import com.impatient0.envoy.simulator.SimulationTrace.PeerMessagePoint;
import com.impatient0.envoy.simulator.SimulationTrace.ScenarioTrace;
import com.impatient0.envoy.simulator.SimulationTrace.TimeInterval;
import com.impatient0.envoy.simulator.SimulationTrace.TurnTrace;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure-Java deterministic offline pacing simulator (ADR 0005 §5).
 * Replays chronological {@code messages.db} traces across production {@link PolicyResolver},
 * {@link FocusPacingEngine}, {@link MacroAvailabilityPlanner}, and {@link TurnPacingClassifier}
 * on a virtual timeline without Spring startup or real wall-clock sleeps.
 */
public final class OfflinePacingSimulator {

    public static final long DEFAULT_HUMAN_SESSION_CAP_SEC = 86_400L;
    private static final int REPLY_TURN_GAP_SEC = 60;
    private static final List<ReplyBubble> DEFAULT_SYNTHETIC_BUBBLES =
            List.of(new ReplyBubble("Got it, sounds good.", 20, false));

    // Mirror tg-cadence motor-only reading pause & typing bounds (ADR 0004 §3, ADR 0005 §1).
    private static final double READING_CHARS_PER_SEC_MIN = 15.0;
    private static final double READING_CHARS_PER_SEC_MAX = 25.0;
    private static final double READING_EXTRA_MIN_SEC = 1.0;
    private static final double READING_EXTRA_MAX_SEC = 3.0;
    private static final double READING_PAUSE_MIN_SEC = 1.5;
    private static final double READING_PAUSE_MAX_SEC = 15.0;

    private static final double TYPING_CHARS_PER_MIN_MIN = 380.0;
    private static final double TYPING_CHARS_PER_MIN_MAX = 520.0;
    private static final double TYPING_DURATION_MIN_SEC = 0.6;
    private static final double TYPING_DURATION_MAX_SEC = 20.0;
    private static final long IN_CHAT_TYPING_POST_LLM_FLOOR_MS = 300L;
    private static final int INTER_BUBBLE_SHORT_THRESHOLD = 20;
    private static final double INTER_BUBBLE_SHORT_MIN_SEC = 0.4;
    private static final double INTER_BUBBLE_SHORT_MAX_SEC = 1.2;
    private static final double INTER_BUBBLE_LONG_MIN_SEC = 1.0;
    private static final double INTER_BUBBLE_LONG_MAX_SEC = 2.5;

    public record SimulationOutcome(SimulationReport report, SimulationTrace trace) {
        public SimulationOutcome {
            Objects.requireNonNull(report, "report must not be null");
            Objects.requireNonNull(trace, "trace must not be null");
        }
    }

    public record PooledSimulationResult(
            double[] replyDelaysSec,
            int simulatedTurns,
            double onlineDutyCycle,
            int inChatTurns,
            int warmTurns,
            int coldTurns,
            int quietClampedTurns,
            QuantileStats humanBaselineReplySec) {

        public PooledSimulationResult {
            replyDelaysSec = replyDelaysSec == null ? new double[0] : replyDelaysSec;
        }
    }

    /**
     * Fast pooled multi-seed simulation across {@code seed..seed+poolSeeds-1} using an already-composed
     * {@link PolicyCatalog} without building per-turn {@link SimulationTrace} objects (ADR 0008 §3).
     */
    public PooledSimulationResult simulatePooled(
            TraceDataset dataset,
            PolicyCatalog composedCatalog,
            SimulationConfig baseConfig,
            int poolSeeds) {
        Objects.requireNonNull(dataset, "dataset must not be null");
        Objects.requireNonNull(composedCatalog, "composedCatalog must not be null");
        Objects.requireNonNull(baseConfig, "baseConfig must not be null");
        if (poolSeeds <= 0) {
            throw new IllegalArgumentException("poolSeeds must be positive: " + poolSeeds);
        }

        PolicyResolver resolver = PolicyResolver.forStaticCatalog(composedCatalog);
        List<ResolvedContact> activeContacts = new ArrayList<>();
        for (ContactTrace contact : dataset.contacts()) {
            ResolvedPolicy policy = resolver.resolve(contact.chatId(), contact.tags());
            if (baseConfig.includeNonAutonomous() || policy.mode() == PolicyMode.AUTONOMOUS) {
                activeContacts.add(new ResolvedContact(contact, policy));
            }
        }
        activeContacts.sort(Comparator.comparingLong(c -> c.contact().chatId()));

        List<ContactTrace> baselineContacts = activeContacts.isEmpty()
                ? dataset.contacts()
                : activeContacts.stream().map(ResolvedContact::contact).toList();
        QuantileStats humanBaseline = extractHumanBaseline(
                baselineContacts, baseConfig.humanBaselineSessionCapSec(), baseConfig.sessionGapSec());

        long baseMinTsMs = Long.MAX_VALUE;
        long baseMaxTsMs = Long.MIN_VALUE;
        for (ResolvedContact rc : activeContacts) {
            for (TraceMessage msg : rc.contact().messages()) {
                long ms = msg.timestampSec() * 1000L;
                if (ms < baseMinTsMs) {
                    baseMinTsMs = ms;
                }
                if (ms > baseMaxTsMs) {
                    baseMaxTsMs = ms;
                }
            }
        }

        List<Double> pooledDelays = new ArrayList<>();
        int totalTurns = 0;
        double dutySum = 0.0;
        int inChat = 0;
        int warm = 0;
        int cold = 0;
        int quietClamped = 0;

        for (int k = 0; k < poolSeeds; k++) {
            SimulationConfig seedCfg = baseConfig.withSeed(baseConfig.seed() + k);
            ScenarioExecution exec = runSingleScenario(
                    activeContacts,
                    composedCatalog,
                    seedCfg,
                    "pool-" + k,
                    baseMinTsMs,
                    baseMaxTsMs,
                    false);
            pooledDelays.addAll(exec.rawReplyDelaysSec());
            totalTurns += exec.simulatedTurns();
            dutySum += exec.onlineDutyCycle();
            inChat += exec.inChatTurns();
            warm += exec.warmTurns();
            cold += exec.coldTurns();
            quietClamped += exec.quietClampedTurns();
        }

        double[] delaysArr = new double[pooledDelays.size()];
        for (int i = 0; i < pooledDelays.size(); i++) {
            delaysArr[i] = pooledDelays.get(i);
        }
        return new PooledSimulationResult(
                delaysArr,
                totalTurns,
                dutySum / poolSeeds,
                inChat,
                warm,
                cold,
                quietClamped,
                humanBaseline);
    }

    public SimulationReport simulate(
            TraceDataset dataset,
            PolicyCatalog catalog,
            SimulationConfig config,
            String dbPathLabel,
            String policiesPathLabel) {
        return simulateWithTrace(dataset, catalog, config, dbPathLabel, policiesPathLabel).report();
    }

    public SimulationOutcome simulateWithTrace(
            TraceDataset dataset,
            PolicyCatalog catalog,
            SimulationConfig config,
            String dbPathLabel,
            String policiesPathLabel) {
        Objects.requireNonNull(dataset, "dataset must not be null");
        Objects.requireNonNull(catalog, "catalog must not be null");
        Objects.requireNonNull(config, "config must not be null");
        return runScenarios(dataset, catalog, config, List.of(ScenarioSpec.fromConfig(config)), dbPathLabel, policiesPathLabel);
    }

    public SimulationReport simulateSweep(
            TraceDataset dataset,
            PolicyCatalog catalog,
            SimulationConfig baseConfig,
            String dbPathLabel,
            String policiesPathLabel) {
        return simulateSweepWithTrace(dataset, catalog, baseConfig, dbPathLabel, policiesPathLabel).report();
    }

    public SimulationOutcome simulateSweepWithTrace(
            TraceDataset dataset,
            PolicyCatalog catalog,
            SimulationConfig baseConfig,
            String dbPathLabel,
            String policiesPathLabel) {
        Objects.requireNonNull(dataset, "dataset must not be null");
        Objects.requireNonNull(catalog, "catalog must not be null");
        Objects.requireNonNull(baseConfig, "baseConfig must not be null");
        List<ScenarioSpec> sweep = List.of(
                new ScenarioSpec("baseline", null),
                new ScenarioSpec("dwell=low", TurnPacingClassifier.Level.LOW),
                new ScenarioSpec("dwell=normal", TurnPacingClassifier.Level.NORMAL),
                new ScenarioSpec("dwell=high", TurnPacingClassifier.Level.HIGH));
        return runScenarios(dataset, catalog, baseConfig, sweep, dbPathLabel, policiesPathLabel);
    }

    private SimulationOutcome runScenarios(
            TraceDataset dataset,
            PolicyCatalog baselineCatalog,
            SimulationConfig baseConfig,
            List<ScenarioSpec> specs,
            String dbPathLabel,
            String policiesPathLabel) {
        Map<Long, PolicyMode> legacyModes = new LinkedHashMap<>();
        for (ContactTrace contact : dataset.contacts()) {
            if (contact.modeOverride() != null) {
                legacyModes.put(contact.chatId(), contact.modeOverride());
            }
        }
        PolicyCatalog catalog = CompositePolicyCatalogProvider.composeOffline(
                baselineCatalog, null, dataset.policyOverrides(), legacyModes, new PolicyLoader(), JsonMapper.builder().build());
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalog);
        List<ResolvedContact> activeContacts = new ArrayList<>();
        for (ContactTrace contact : dataset.contacts()) {
            // ADR 0007 §1: Resolve policy uniformly through the composed PolicyCatalog (including policy_overrides).
            ResolvedPolicy policy = resolver.resolve(contact.chatId(), contact.tags());
            if (baseConfig.includeNonAutonomous() || policy.mode() == PolicyMode.AUTONOMOUS) {
                activeContacts.add(new ResolvedContact(contact, policy));
            }
        }
        activeContacts.sort(Comparator.comparingLong(c -> c.contact().chatId()));

        List<ContactTrace> baselineContacts = activeContacts.isEmpty()
                ? dataset.contacts()
                : activeContacts.stream().map(ResolvedContact::contact).toList();
        QuantileStats humanBaseline = extractHumanBaseline(
                baselineContacts, baseConfig.humanBaselineSessionCapSec(), baseConfig.sessionGapSec());

        long baseMinTsMs = Long.MAX_VALUE;
        long baseMaxTsMs = Long.MIN_VALUE;
        for (ResolvedContact rc : activeContacts) {
            for (TraceMessage msg : rc.contact().messages()) {
                long ms = msg.timestampSec() * 1000L;
                if (ms < baseMinTsMs) {
                    baseMinTsMs = ms;
                }
                if (ms > baseMaxTsMs) {
                    baseMaxTsMs = ms;
                }
            }
        }

        List<ScenarioExecution> executions = new ArrayList<>(specs.size());
        long maxObservedSpanMs = (baseMinTsMs <= baseMaxTsMs) ? (baseMaxTsMs - baseMinTsMs) : 0L;
        long maxObservedEndMs = baseMaxTsMs;
        for (ScenarioSpec spec : specs) {
            ScenarioExecution exec = runSingleScenario(
                    activeContacts,
                    catalog,
                    baseConfig.withDwellOverride(spec.dwellOverride()),
                    spec.label(),
                    baseMinTsMs,
                    baseMaxTsMs,
                    true);
            executions.add(exec);
            if (exec.spanMs() > maxObservedSpanMs) {
                maxObservedSpanMs = exec.spanMs();
            }
            if (exec.maxEndMs() > maxObservedEndMs) {
                maxObservedEndMs = exec.maxEndMs();
            }
        }

        List<ScenarioResult> scenarioResults = executions.stream()
                .map(ScenarioExecution::toResult)
                .toList();
        List<ScenarioTrace> scenarioTraces = executions.stream()
                .map(ScenarioExecution::toTrace)
                .toList();

        List<ContactInfo> contactInfos = new ArrayList<>(activeContacts.size());
        for (ResolvedContact rc : activeContacts) {
            ContactTrace contact = rc.contact();
            ResolvedPolicy policy = rc.policy();
            List<PeerMessagePoint> peerPoints = new ArrayList<>();
            for (TraceMessage msg : contact.messages()) {
                if (!msg.isOutgoing()) {
                    peerPoints.add(new PeerMessagePoint(msg.msgId(), msg.timestampSec() * 1000L, msg.charLen()));
                }
            }
            List<HumanReplyPoint> humanReplies = extractHumanReplyPoints(
                    contact, baseConfig.humanBaselineSessionCapSec(), baseConfig.sessionGapSec());
            List<String> windows = policy.availabilityWindows().stream()
                    .map(AvailabilityWindow::toString)
                    .toList();
            contactInfos.add(new ContactInfo(
                    contact.chatId(),
                    contact.displayName(),
                    policy.primaryTag(),
                    contact.tags(),
                    policy.earlyReadBeforeLlm().name().toLowerCase(Locale.ROOT),
                    windows,
                    peerPoints,
                    humanReplies));
        }

        String safeDbLabel = dbPathLabel == null ? "" : dbPathLabel;
        String safePoliciesLabel = policiesPathLabel == null ? "" : policiesPathLabel;

        SimulationReport report = new SimulationReport(
                safeDbLabel,
                safePoliciesLabel,
                baseConfig.timezone().getId(),
                baseConfig.seed(),
                baseConfig.llmLatencySec(),
                dataset.contacts().size(),
                activeContacts.size(),
                dataset.totalMessages(),
                maxObservedSpanMs / 1000.0,
                humanBaseline,
                scenarioResults);

        SimulationTrace trace = new SimulationTrace(
                safeDbLabel,
                safePoliciesLabel,
                baseConfig.timezone().getId(),
                baseConfig.seed(),
                baseConfig.llmLatencySec(),
                catalog.defaults().focus().halfLife().toMillis() / 1000.0,
                catalog.defaults().semanticClassifier().patienceValues().normal(),
                baseMinTsMs == Long.MAX_VALUE ? 0L : baseMinTsMs,
                maxObservedEndMs == Long.MIN_VALUE ? 0L : maxObservedEndMs,
                contactInfos,
                scenarioTraces);

        return new SimulationOutcome(report, trace);
    }

    private ScenarioExecution runSingleScenario(
            List<ResolvedContact> activeContacts,
            PolicyCatalog catalog,
            SimulationConfig config,
            String label,
            long baseMinTsMs,
            long baseMaxTsMs,
            boolean collectTrace) {
        Random rng = new Random(config.seed());
        PolicyCatalogProvider catalogProvider = PolicyCatalogProvider.staticCatalog(catalog);
        FocusPacingEngine focusEngine = new FocusPacingEngine(catalogProvider, rng::nextDouble);
        RunnerProperties runnerProperties = new RunnerProperties();
        runnerProperties.setTimezone(config.timezone().getId());
        MacroAvailabilityPlanner availabilityPlanner =
                new MacroAvailabilityPlanner(catalogProvider, runnerProperties, rng::nextDouble);
        TurnPacingClassifier pacingClassifier = TurnPacingClassifier.deterministicOnly(catalogProvider);
        PolicyCatalog.Defaults.BurstSettle burstCfg = catalog.defaults().burstSettle();

        MetricAccumulator overall = new MetricAccumulator();
        Map<String, ProfileAccumulator> byProfile = new LinkedHashMap<>();
        List<OnlineInterval> onlineIntervals = new ArrayList<>();
        List<ChatTrace> chatTraces = collectTrace ? new ArrayList<>(activeContacts.size()) : List.of();
        long maxOnlineEndMs = baseMaxTsMs;

        for (ResolvedContact rc : activeContacts) {
            ContactTrace contact = rc.contact();
            ResolvedPolicy policy = rc.policy();
            ProfileAccumulator profileAcc = byProfile.computeIfAbsent(
                    policy.primaryTag(), k -> new ProfileAccumulator(k));
            profileAcc.chats++;

            List<TurnTrace> chatTurns = collectTrace ? new ArrayList<>() : List.of();
            List<FocusKnot> focusKnots = collectTrace ? new ArrayList<>() : List.of();
            List<TimeInterval> chatInChatIntervals = collectTrace ? new ArrayList<>() : List.of();
            List<TimeInterval> chatOnlineIntervals = collectTrace ? new ArrayList<>() : List.of();

            List<PeerEvent> peerEvents = extractPeerEvents(contact.messages());
            if (peerEvents.isEmpty()) {
                if (collectTrace) {
                    chatTraces.add(new ChatTrace(
                            contact.chatId(),
                            policy.primaryTag(),
                            chatTurns,
                            focusKnots,
                            chatInChatIntervals,
                            chatOnlineIntervals));
                }
                continue;
            }

            Instant busyUntil = null;
            Instant viewportOpenUntil = null;
            Instant lastInChatAt = null;
            List<TurnPacingClassifier.TurnContextLine> rollingContext = new ArrayList<>();
            SettledBurst prefetchedBurst = null;
            int idx = 0;

            while (prefetchedBurst != null || idx < peerEvents.size()) {
                SettledBurst burst;
                if (prefetchedBurst != null) {
                    burst = prefetchedBurst;
                    prefetchedBurst = null;
                } else {
                    burst = settleNextBurst(peerEvents, idx, burstCfg, rng);
                    idx = burst.nextIdx();
                }

                double initialSettleSec = durationSec(burst.firstArrival(), burst.settledAt());
                overall.burstSettleLatencySec.add(initialSettleSec);
                profileAcc.metrics.burstSettleLatencySec.add(initialSettleSec);

                List<PeerEvent> mergedEvents = new ArrayList<>(burst.events());
                Instant firstArrival = burst.firstArrival();
                Instant lastArrival = burst.lastArrival();
                Instant settledAt = burst.settledAt();

                Instant wakeAt;
                boolean daemonInChatAtSettle;
                double focusBeforeSettle;
                double focusAtSettle;
                Duration effectivePickupDelay;
                boolean quietHoursClamped;
                if (busyUntil != null && settledAt.isBefore(busyUntil)) {
                    daemonInChatAtSettle = viewportOpenUntil != null && settledAt.isBefore(viewportOpenUntil);
                    Long lastInChatSec = resolveLastInChatSec(daemonInChatAtSettle, settledAt, lastInChatAt);
                    focusBeforeSettle = focusEngine.currentFocus(policy, contact.chatId(), settledAt);
                    focusAtSettle = focusEngine.recordPeerMessages(
                            policy, contact.chatId(), mergedEvents.size(), daemonInChatAtSettle, lastInChatSec, settledAt);
                    if (collectTrace) {
                        focusKnots.add(new FocusKnot(
                                settledAt.toEpochMilli(), focusBeforeSettle, focusAtSettle, "peer_message"));
                    }
                    effectivePickupDelay = Duration.ZERO;
                    quietHoursClamped = false;
                    wakeAt = busyUntil;
                } else {
                    daemonInChatAtSettle = viewportOpenUntil != null && settledAt.isBefore(viewportOpenUntil);
                    Long lastInChatSec = resolveLastInChatSec(daemonInChatAtSettle, settledAt, lastInChatAt);
                    focusBeforeSettle = focusEngine.currentFocus(policy, contact.chatId(), settledAt);
                    focusAtSettle = focusEngine.recordPeerMessages(
                            policy, contact.chatId(), mergedEvents.size(), daemonInChatAtSettle, lastInChatSec, settledAt);
                    if (collectTrace) {
                        focusKnots.add(new FocusKnot(
                                settledAt.toEpochMilli(), focusBeforeSettle, focusAtSettle, "peer_message"));
                    }
                    effectivePickupDelay = focusEngine.samplePickupDelay(policy, focusAtSettle, daemonInChatAtSettle);
                    wakeAt = availabilityPlanner.planWake(policy, contact.chatId(), settledAt, effectivePickupDelay);
                    quietHoursClamped = wakeAt.isAfter(settledAt.plus(effectivePickupDelay));

                    // Coalesce follow-up peer bursts that settle before the scheduled wake fires (ADR 0004 §3).
                    while (idx < peerEvents.size() && !peerEvents.get(idx).arrival().isAfter(wakeAt)) {
                        SettledBurst nextBurst = settleNextBurst(peerEvents, idx, burstCfg, rng);
                        if (nextBurst.settledAt().isAfter(wakeAt)) {
                            prefetchedBurst = nextBurst;
                            idx = nextBurst.nextIdx();
                            break;
                        }
                        idx = nextBurst.nextIdx();
                        double nextSettleSec = durationSec(nextBurst.firstArrival(), nextBurst.settledAt());
                        overall.burstSettleLatencySec.add(nextSettleSec);
                        profileAcc.metrics.burstSettleLatencySec.add(nextSettleSec);

                        mergedEvents.addAll(nextBurst.events());
                        lastArrival = nextBurst.lastArrival();
                        Instant nextSettledAt = nextBurst.settledAt();
                        settledAt = nextSettledAt;

                        boolean nextInChat = viewportOpenUntil != null && nextSettledAt.isBefore(viewportOpenUntil);
                        Long nextLastInChatSec = resolveLastInChatSec(nextInChat, nextSettledAt, lastInChatAt);
                        double nextFocusBefore = focusEngine.currentFocus(policy, contact.chatId(), nextSettledAt);
                        double nextFocus = focusEngine.recordPeerMessages(
                                policy,
                                contact.chatId(),
                                nextBurst.events().size(),
                                nextInChat,
                                nextLastInChatSec,
                                nextSettledAt);
                        if (collectTrace) {
                            focusKnots.add(new FocusKnot(
                                    nextSettledAt.toEpochMilli(), nextFocusBefore, nextFocus, "peer_message"));
                        }
                        focusAtSettle = nextFocus;
                        Duration remaining = Duration.between(nextSettledAt, wakeAt);
                        Duration acceleratedDelay = focusEngine.acceleratePendingDelay(
                                policy, remaining, nextFocusBefore, nextFocus, nextInChat);
                        Instant candidateWake = availabilityPlanner.planWake(
                                policy, contact.chatId(), nextSettledAt, acceleratedDelay);
                        if (candidateWake.isBefore(wakeAt)) {
                            wakeAt = candidateWake;
                            effectivePickupDelay = acceleratedDelay;
                            quietHoursClamped = candidateWake.isAfter(nextSettledAt.plus(acceleratedDelay));
                        }
                    }
                }

                Instant turnStart = (busyUntil != null && wakeAt.isBefore(busyUntil)) ? busyUntil : wakeAt;
                boolean daemonInChatAtTurnStart = viewportOpenUntil != null && turnStart.isBefore(viewportOpenUntil);
                Long turnLastInChatSec = resolveLastInChatSec(daemonInChatAtTurnStart, turnStart, lastInChatAt);
                double focusBeforeTurnStart = focusEngine.currentFocus(policy, contact.chatId(), turnStart);
                double focusAtTurnStart = focusEngine.reconcileViewport(
                        policy, contact.chatId(), daemonInChatAtTurnStart, turnLastInChatSec, turnStart);
                if (collectTrace && Math.abs(focusAtTurnStart - focusBeforeTurnStart) > 1e-9) {
                    focusKnots.add(new FocusKnot(
                            turnStart.toEpochMilli(), focusBeforeTurnStart, focusAtTurnStart, "reconcile_turn_start"));
                }

                // Policy-gated early_read_before_llm overlaps mark_as_read with LLM latency (ADR 0005 §3).
                boolean earlyReadEligible = switch (policy.earlyReadBeforeLlm()) {
                    case NEVER -> false;
                    case IN_CHAT_ONLY -> daemonInChatAtTurnStart;
                    case ALWAYS_AFTER_MEDIA_GATE -> true;
                };

                Duration llmLatency = Duration.ofMillis(Math.round(config.llmLatencySec() * 1000.0));
                Instant llmDoneAt = turnStart.plus(llmLatency);
                int unreadChars = countChars(mergedEvents);

                Instant readAt;
                Instant typingStartAt;
                Instant onlineStartAt;
                if (earlyReadEligible) {
                    readAt = turnStart;
                    typingStartAt = llmDoneAt;
                    onlineStartAt = turnStart;
                } else {
                    Duration readingPause = computeReadingPause(unreadChars, rng);
                    readAt = llmDoneAt.plus(readingPause);
                    typingStartAt = readAt;
                    onlineStartAt = llmDoneAt;
                }

                List<ReplyBubble> outgoingBubbles = resolveOutgoingBubbles(mergedEvents);
                Duration firstBubbleTyping = computeTypingDuration(outgoingBubbles.getFirst().charLen(), rng);
                Instant firstReplyAt;
                if (config.overlapInChatTyping() && earlyReadEligible && daemonInChatAtTurnStart) {
                    long llmMs = llmLatency.toMillis();
                    // ADR 0005 §1, §3: Credit in-chat burst_settle elapsed wait against char-scaled read_beat
                    // down to a 0.5s floor, matching DialogTurnRunner's v1.3 typing_delay_sec calculation.
                    double readBeatSec = focusEngine.computeInChatReadBeatSec(unreadChars);
                    double settleElapsedSec = durationSec(lastArrival, settledAt);
                    if (settleElapsedSec > 0.0) {
                        readBeatSec = Math.max(0.5, readBeatSec - settleElapsedSec);
                    }
                    long readBeatMs = Math.round(readBeatSec * 1000.0);
                    long reactionBeatMs = Math.min(llmMs, readBeatMs);
                    typingStartAt = turnStart.plusMillis(reactionBeatMs);
                    long creditedMs = Math.max(0L, llmMs - reactionBeatMs);
                    long remainingTypingMs = Math.max(
                            IN_CHAT_TYPING_POST_LLM_FLOOR_MS,
                            firstBubbleTyping.toMillis() - creditedMs);
                    firstReplyAt = llmDoneAt.plusMillis(remainingTypingMs);
                } else {
                    firstReplyAt = typingStartAt.plus(firstBubbleTyping);
                }
                Instant sendCompleteAt = firstReplyAt;
                for (int b = 1; b < outgoingBubbles.size(); b++) {
                    ReplyBubble bubble = outgoingBubbles.get(b);
                    sendCompleteAt = sendCompleteAt
                            .plus(computeInterBubblePause(bubble.charLen(), rng))
                            .plus(computeTypingDuration(bubble.charLen(), rng));
                }

                appendTurnContext(rollingContext, mergedEvents, outgoingBubbles);

                TurnPacingClassifier.PacingDecision decision = config.dwellOverride() != null
                        ? new TurnPacingClassifier.PacingDecision(
                                config.dwellOverride(), TurnPacingClassifier.Level.NORMAL, false)
                        : classifyOutgoingBubbles(pacingClassifier, contact.chatId(), rollingContext, outgoingBubbles);
                double dwellBoost = pacingClassifier.resolveDwellBoost(decision.dwell());
                double patienceValue = pacingClassifier.resolvePatience(decision.patience(), policy.typingPatience());
                double focusBeforeSend = focusEngine.currentFocus(policy, contact.chatId(), sendCompleteAt);
                double nextFocus = focusEngine.recordOutboundSend(policy, contact.chatId(), dwellBoost, sendCompleteAt);
                if (collectTrace) {
                    focusKnots.add(new FocusKnot(
                            sendCompleteAt.toEpochMilli(), focusBeforeSend, nextFocus, "outbound_send"));
                }
                double holdInChatSec = focusEngine.sampleHoldInChatSec(policy, nextFocus);
                double offlineDelaySec = focusEngine.sampleOfflineDelaySec(policy, nextFocus);

                double timeToReadSec = durationSec(lastArrival, readAt);
                double timeToFirstReplySec = durationSec(lastArrival, firstReplyAt);

                overall.simulatedTurns++;
                overall.timeToReadSec.add(timeToReadSec);
                overall.timeToFirstReplySec.add(timeToFirstReplySec);
                overall.inChatDwellSec.add(holdInChatSec);

                profileAcc.metrics.simulatedTurns++;
                profileAcc.metrics.timeToReadSec.add(timeToReadSec);
                profileAcc.metrics.timeToFirstReplySec.add(timeToFirstReplySec);
                profileAcc.metrics.inChatDwellSec.add(holdInChatSec);

                busyUntil = sendCompleteAt;
                viewportOpenUntil = sendCompleteAt.plusMillis(Math.round(holdInChatSec * 1000.0));
                lastInChatAt = viewportOpenUntil;
                Instant onlineEndAt = viewportOpenUntil.plusMillis(Math.round(offlineDelaySec * 1000.0));

                if (collectTrace && viewportOpenUntil.isAfter(sendCompleteAt)) {
                    chatInChatIntervals.add(new TimeInterval(
                            sendCompleteAt.toEpochMilli(), viewportOpenUntil.toEpochMilli()));
                }

                long onlineStartMs = onlineStartAt.toEpochMilli();
                long onlineEndMs = onlineEndAt.toEpochMilli();
                if (onlineEndMs > onlineStartMs) {
                    onlineIntervals.add(new OnlineInterval(onlineStartMs, onlineEndMs));
                    if (collectTrace) {
                        chatOnlineIntervals.add(new TimeInterval(onlineStartMs, onlineEndMs));
                    }
                    if (onlineEndMs > maxOnlineEndMs) {
                        maxOnlineEndMs = onlineEndMs;
                    }
                }

                String regime = classifyRegime(quietHoursClamped, daemonInChatAtSettle, focusBeforeSettle);
                switch (regime) {
                    case "in_chat" -> overall.inChatTurns++;
                    case "warm" -> overall.warmTurns++;
                    case "cold" -> overall.coldTurns++;
                    case "quiet_clamped" -> overall.quietClampedTurns++;
                    default -> overall.coldTurns++;
                }
                if (collectTrace) {
                    chatTurns.add(new TurnTrace(
                            chatTurns.size(),
                            mergedEvents.size(),
                            unreadChars,
                            outgoingBubbles.size(),
                            firstArrival.toEpochMilli(),
                            lastArrival.toEpochMilli(),
                            settledAt.toEpochMilli(),
                            wakeAt.toEpochMilli(),
                            turnStart.toEpochMilli(),
                            effectivePickupDelay.toMillis() / 1000.0,
                            quietHoursClamped,
                            daemonInChatAtSettle,
                            daemonInChatAtTurnStart,
                            earlyReadEligible,
                            readAt.toEpochMilli(),
                            llmDoneAt.toEpochMilli(),
                            typingStartAt.toEpochMilli(),
                            firstReplyAt.toEpochMilli(),
                            sendCompleteAt.toEpochMilli(),
                            focusBeforeSettle,
                            focusAtSettle,
                            focusAtTurnStart,
                            nextFocus,
                            decision.dwell().name().toLowerCase(Locale.ROOT),
                            dwellBoost,
                            decision.patience().name().toLowerCase(Locale.ROOT),
                            patienceValue,
                            holdInChatSec,
                            viewportOpenUntil.toEpochMilli(),
                            offlineDelaySec,
                            onlineStartMs,
                            onlineEndMs,
                            timeToReadSec,
                            timeToFirstReplySec,
                            regime));
                }
            }

            if (collectTrace) {
                chatTraces.add(new ChatTrace(
                        contact.chatId(),
                        policy.primaryTag(),
                        chatTurns,
                        focusKnots,
                        chatInChatIntervals,
                        chatOnlineIntervals));
            }
        }

        long spanMs = (baseMinTsMs <= maxOnlineEndMs && baseMinTsMs != Long.MAX_VALUE)
                ? (maxOnlineEndMs - baseMinTsMs)
                : 0L;
        double dutyCycle = computeMergedDutyCycle(
                onlineIntervals, baseMinTsMs, maxOnlineEndMs, config.excludedSpanMs());

        List<ProfileMetrics> profileMetrics = byProfile.values().stream()
                .map(ProfileAccumulator::toMetrics)
                .toList();

        return new ScenarioExecution(
                label,
                overall.simulatedTurns,
                dutyCycle,
                spanMs,
                maxOnlineEndMs,
                QuantileStats.fromValues(overall.burstSettleLatencySec),
                QuantileStats.fromValues(overall.timeToReadSec),
                QuantileStats.fromValues(overall.timeToFirstReplySec),
                QuantileStats.fromValues(overall.inChatDwellSec),
                overall.timeToFirstReplySec,
                overall.inChatTurns,
                overall.warmTurns,
                overall.coldTurns,
                overall.quietClampedTurns,
                profileMetrics,
                chatTraces);
    }

    private static String classifyRegime(
            boolean quietHoursClamped, boolean daemonInChatAtSettle, double focusBeforeSettle) {
        if (quietHoursClamped) {
            return "quiet_clamped";
        }
        if (daemonInChatAtSettle) {
            return "in_chat";
        }
        if (focusBeforeSettle >= 0.05) {
            return "warm";
        }
        return "cold";
    }

    private static List<HumanReplyPoint> extractHumanReplyPoints(
            ContactTrace contact, long sessionCapSec, long sessionGapSec) {
        List<HumanReplyPoint> replies = new ArrayList<>();
        boolean pendingPeerTurn = false;
        long lastPeerTs = 0L;
        Long prevMsgTs = null;
        for (TraceMessage msg : contact.messages()) {
            if (sessionGapSec > 0L && prevMsgTs != null && (msg.timestampSec() - prevMsgTs) >= sessionGapSec) {
                pendingPeerTurn = false;
            }
            prevMsgTs = msg.timestampSec();
            if (!msg.isOutgoing()) {
                lastPeerTs = msg.timestampSec();
                pendingPeerTurn = true;
            } else if (pendingPeerTurn) {
                if (msg.isAuthenticOwnerReply()) {
                    long delta = msg.timestampSec() - lastPeerTs;
                    if (delta >= 0L && delta <= sessionCapSec) {
                        replies.add(new HumanReplyPoint(
                                lastPeerTs * 1000L,
                                msg.timestampSec() * 1000L,
                                (double) delta,
                                msg.origin()));
                    }
                }
                pendingPeerTurn = false;
            }
        }
        return replies;
    }

    static QuantileStats extractHumanBaseline(List<ContactTrace> contacts, long sessionCapSec) {
        return extractHumanBaseline(contacts, sessionCapSec, 0L);
    }

    static QuantileStats extractHumanBaseline(
            List<ContactTrace> contacts, long sessionCapSec, long sessionGapSec) {
        List<Double> replyDelaysSec = new ArrayList<>();
        for (ContactTrace contact : contacts) {
            boolean pendingPeerTurn = false;
            long lastPeerTs = 0L;
            Long prevMsgTs = null;
            for (TraceMessage msg : contact.messages()) {
                if (sessionGapSec > 0L && prevMsgTs != null && (msg.timestampSec() - prevMsgTs) >= sessionGapSec) {
                    pendingPeerTurn = false;
                }
                prevMsgTs = msg.timestampSec();
                if (!msg.isOutgoing()) {
                    lastPeerTs = msg.timestampSec();
                    pendingPeerTurn = true;
                } else if (pendingPeerTurn) {
                    if (msg.isAuthenticOwnerReply()) {
                        long delta = msg.timestampSec() - lastPeerTs;
                        if (delta >= 0L && delta <= sessionCapSec) {
                            replyDelaysSec.add((double) delta);
                        }
                    }
                    pendingPeerTurn = false;
                }
            }
        }
        return QuantileStats.fromValues(replyDelaysSec);
    }

    private static List<PeerEvent> extractPeerEvents(List<TraceMessage> messages) {
        List<PeerEvent> events = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            TraceMessage msg = messages.get(i);
            if (msg.isOutgoing()) {
                continue;
            }
            List<ReplyBubble> replyBubbles = new ArrayList<>();
            Long lastReplyTs = null;
            for (int j = i + 1; j < messages.size(); j++) {
                TraceMessage next = messages.get(j);
                if (!next.isOutgoing()) {
                    break;
                }
                if (lastReplyTs != null && (next.timestampSec() - lastReplyTs) >= REPLY_TURN_GAP_SEC) {
                    break;
                }
                if (next.text() != null) {
                    if (!next.text().isBlank()) {
                        String stripped = next.text().strip();
                        replyBubbles.add(new ReplyBubble(stripped, stripped.length(), next.endsWithQuestion()));
                        lastReplyTs = next.timestampSec();
                    } else if (lastReplyTs == null) {
                        lastReplyTs = next.timestampSec();
                    }
                } else if (next.charLen() > 0 || next.endsWithQuestion()) {
                    replyBubbles.add(new ReplyBubble(null, next.charLen(), next.endsWithQuestion()));
                    lastReplyTs = next.timestampSec();
                } else if (lastReplyTs == null) {
                    lastReplyTs = next.timestampSec();
                }
            }
            events.add(new PeerEvent(
                    Instant.ofEpochSecond(msg.timestampSec()),
                    msg.text(),
                    msg.mediaType(),
                    msg.charLen(),
                    replyBubbles));
        }
        return events;
    }

    private static SettledBurst settleNextBurst(
            List<PeerEvent> events,
            int startIdx,
            PolicyCatalog.Defaults.BurstSettle cfg,
            Random rng) {
        PeerEvent first = events.get(startIdx);
        Instant firstArrival = first.arrival();
        Instant lastArrival = firstArrival;
        Instant maxDeadline = firstArrival.plus(cfg.maxWait());
        Instant targetAt = minInstant(maxDeadline, firstArrival.plus(sampleBurstDelayForEvent(cfg, first, rng)));

        List<PeerEvent> collected = new ArrayList<>();
        collected.add(first);
        int nextIdx = startIdx + 1;
        while (nextIdx < events.size()) {
            PeerEvent candidate = events.get(nextIdx);
            if (candidate.arrival().isAfter(targetAt)) {
                break;
            }
            collected.add(candidate);
            lastArrival = candidate.arrival();
            targetAt = minInstant(maxDeadline, lastArrival.plus(sampleBurstDelayForEvent(cfg, candidate, rng)));
            nextIdx++;
        }
        return new SettledBurst(collected, firstArrival, lastArrival, targetAt, nextIdx);
    }

    private static Duration sampleBurstDelayForEvent(
            PolicyCatalog.Defaults.BurstSettle cfg, PeerEvent event, Random rng) {
        Duration delay = sampleBurstBaseDelay(cfg, rng);
        if (isCaptionMediaType(event.mediaType())) {
            // ADR 0005 §1: Give caption-prone media (photo/video/document) extra settle grace for follow-up text.
            delay = delay.plus(cfg.mediaGrace());
        }
        return delay;
    }

    private static boolean isCaptionMediaType(String mediaType) {
        if (mediaType == null || mediaType.isBlank()) {
            return false;
        }
        return switch (mediaType.trim().toLowerCase(Locale.ROOT)) {
            case "photo", "video", "document" -> true;
            default -> false;
        };
    }

    private static Duration sampleBurstBaseDelay(PolicyCatalog.Defaults.BurstSettle cfg, Random rng) {
        long minNanos = Math.max(0L, cfg.baseMin().toNanos());
        long maxNanos = Math.max(minNanos, cfg.baseMax().toNanos());
        if (maxNanos == minNanos) {
            return Duration.ofNanos(minNanos);
        }
        long sampled = minNanos + Math.round(rng.nextDouble() * (maxNanos - minNanos));
        return Duration.ofNanos(Math.min(maxNanos, Math.max(minNanos, sampled)));
    }

    private static Duration computeReadingPause(int unreadChars, Random rng) {
        double charsPerSec = uniform(rng, READING_CHARS_PER_SEC_MIN, READING_CHARS_PER_SEC_MAX);
        double extra = uniform(rng, READING_EXTRA_MIN_SEC, READING_EXTRA_MAX_SEC);
        double raw = (Math.max(0, unreadChars) / charsPerSec) + extra;
        double clamped = Math.max(READING_PAUSE_MIN_SEC, Math.min(READING_PAUSE_MAX_SEC, raw));
        return Duration.ofMillis(Math.round(clamped * 1000.0));
    }

    private static Duration computeTypingDuration(int bubbleCharLen, Random rng) {
        double charsPerMin = uniform(rng, TYPING_CHARS_PER_MIN_MIN, TYPING_CHARS_PER_MIN_MAX);
        int len = Math.max(0, bubbleCharLen);
        double base = len / (charsPerMin / 60.0);
        double sigma = Math.max(0.15, base * 0.1);
        double raw = base + rng.nextGaussian() * sigma;
        double clamped = Math.max(TYPING_DURATION_MIN_SEC, Math.min(TYPING_DURATION_MAX_SEC, raw));
        return Duration.ofMillis(Math.round(clamped * 1000.0));
    }

    private static Duration computeInterBubblePause(int nextBubbleCharLen, Random rng) {
        int len = Math.max(0, nextBubbleCharLen);
        double sec = len < INTER_BUBBLE_SHORT_THRESHOLD
                ? uniform(rng, INTER_BUBBLE_SHORT_MIN_SEC, INTER_BUBBLE_SHORT_MAX_SEC)
                : uniform(rng, INTER_BUBBLE_LONG_MIN_SEC, INTER_BUBBLE_LONG_MAX_SEC);
        return Duration.ofMillis(Math.round(sec * 1000.0));
    }

    private static double uniform(Random rng, double min, double max) {
        return min + rng.nextDouble() * (max - min);
    }

    private static List<ReplyBubble> resolveOutgoingBubbles(List<PeerEvent> burstEvents) {
        for (int i = burstEvents.size() - 1; i >= 0; i--) {
            List<ReplyBubble> bubbles = burstEvents.get(i).followingReplyBubbles();
            if (!bubbles.isEmpty()) {
                return bubbles;
            }
        }
        return DEFAULT_SYNTHETIC_BUBBLES;
    }

    private static int countChars(List<PeerEvent> events) {
        int sum = 0;
        for (PeerEvent e : events) {
            sum += e.charLen();
        }
        return sum;
    }

    private static void appendTurnContext(
            List<TurnPacingClassifier.TurnContextLine> rolling,
            List<PeerEvent> peerEvents,
            List<ReplyBubble> outgoingBubbles) {
        for (PeerEvent e : peerEvents) {
            if (e.text() != null && !e.text().isBlank()) {
                rolling.add(new TurnPacingClassifier.TurnContextLine("peer", e.text().strip()));
            }
        }
        for (ReplyBubble b : outgoingBubbles) {
            if (b.text() != null && !b.text().isBlank()) {
                rolling.add(new TurnPacingClassifier.TurnContextLine("owner", b.text().strip()));
            }
        }
        while (rolling.size() > 6) {
            rolling.removeFirst();
        }
    }

    private static TurnPacingClassifier.PacingDecision classifyOutgoingBubbles(
            TurnPacingClassifier pacingClassifier,
            long chatId,
            List<TurnPacingClassifier.TurnContextLine> rollingContext,
            List<ReplyBubble> outgoingBubbles) {
        if (outgoingBubbles == null || outgoingBubbles.isEmpty()) {
            return new TurnPacingClassifier.PacingDecision(
                    TurnPacingClassifier.Level.NORMAL, TurnPacingClassifier.Level.NORMAL, false);
        }
        ReplyBubble last = outgoingBubbles.getLast();
        if (last.text() != null) {
            List<String> textBubbles = new ArrayList<>(outgoingBubbles.size());
            for (ReplyBubble b : outgoingBubbles) {
                if (b.text() != null) {
                    textBubbles.add(b.text());
                }
            }
            return pacingClassifier.classify(chatId, rollingContext, textBubbles);
        }
        // ADR 0008 §2: Metadata-only traces (text == null) classify HIGH dwell on trailing '?' and NORMAL otherwise.
        TurnPacingClassifier.Level dwell = last.endsWithQuestion()
                ? TurnPacingClassifier.Level.HIGH
                : TurnPacingClassifier.Level.NORMAL;
        return new TurnPacingClassifier.PacingDecision(dwell, TurnPacingClassifier.Level.NORMAL, false);
    }

    static double computeMergedDutyCycle(
            List<OnlineInterval> intervals, long spanStartMs, long spanEndMs) {
        return computeMergedDutyCycle(intervals, spanStartMs, spanEndMs, 0L);
    }

    static double computeMergedDutyCycle(
            List<OnlineInterval> intervals, long spanStartMs, long spanEndMs, long excludedSpanMs) {
        if (intervals == null || intervals.isEmpty() || spanEndMs <= spanStartMs) {
            return 0.0;
        }
        List<OnlineInterval> clamped = new ArrayList<>();
        for (OnlineInterval iv : intervals) {
            long start = Math.max(spanStartMs, iv.startMs());
            long end = Math.min(spanEndMs, iv.endMs());
            if (end > start) {
                clamped.add(new OnlineInterval(start, end));
            }
        }
        if (clamped.isEmpty()) {
            return 0.0;
        }
        clamped.sort(Comparator.comparingLong(OnlineInterval::startMs).thenComparingLong(OnlineInterval::endMs));

        long mergedMs = 0L;
        long curStart = clamped.getFirst().startMs();
        long curEnd = clamped.getFirst().endMs();
        for (int i = 1; i < clamped.size(); i++) {
            OnlineInterval next = clamped.get(i);
            if (next.startMs() <= curEnd) {
                if (next.endMs() > curEnd) {
                    curEnd = next.endMs();
                }
            } else {
                mergedMs += (curEnd - curStart);
                curStart = next.startMs();
                curEnd = next.endMs();
            }
        }
        mergedMs += (curEnd - curStart);
        long rawSpanMs = spanEndMs - spanStartMs;
        long adjustedSpanMs = Math.max(0L, rawSpanMs - Math.max(0L, excludedSpanMs));
        if (adjustedSpanMs <= 0L) {
            return mergedMs > 0L ? 1.0 : 0.0;
        }
        return Math.max(0.0, Math.min(1.0, mergedMs / (double) adjustedSpanMs));
    }

    private static Long resolveLastInChatSec(boolean daemonInChat, Instant now, Instant lastInChatAt) {
        if (daemonInChat) {
            return Long.valueOf(now.getEpochSecond());
        }
        return lastInChatAt != null ? Long.valueOf(lastInChatAt.getEpochSecond()) : null;
    }

    private static Instant minInstant(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static double durationSec(Instant from, Instant to) {
        return Math.max(0.0, Duration.between(from, to).toMillis() / 1000.0);
    }

    public record SimulationConfig(
            double llmLatencySec,
            long seed,
            ZoneId timezone,
            TurnPacingClassifier.Level dwellOverride,
            long humanBaselineSessionCapSec,
            boolean overlapInChatTyping,
            boolean includeNonAutonomous,
            long excludedSpanMs,
            long sessionGapSec) {

        public SimulationConfig(
                double llmLatencySec,
                long seed,
                ZoneId timezone,
                TurnPacingClassifier.Level dwellOverride,
                long humanBaselineSessionCapSec) {
            this(llmLatencySec, seed, timezone, dwellOverride, humanBaselineSessionCapSec, true, false, 0L, 0L);
        }

        public SimulationConfig(
                double llmLatencySec,
                long seed,
                ZoneId timezone,
                TurnPacingClassifier.Level dwellOverride,
                long humanBaselineSessionCapSec,
                boolean overlapInChatTyping) {
            this(
                    llmLatencySec,
                    seed,
                    timezone,
                    dwellOverride,
                    humanBaselineSessionCapSec,
                    overlapInChatTyping,
                    false,
                    0L,
                    0L);
        }

        public SimulationConfig(
                double llmLatencySec,
                long seed,
                ZoneId timezone,
                TurnPacingClassifier.Level dwellOverride,
                long humanBaselineSessionCapSec,
                boolean overlapInChatTyping,
                boolean includeNonAutonomous) {
            this(
                    llmLatencySec,
                    seed,
                    timezone,
                    dwellOverride,
                    humanBaselineSessionCapSec,
                    overlapInChatTyping,
                    includeNonAutonomous,
                    0L,
                    0L);
        }

        public SimulationConfig {
            if (!Double.isFinite(llmLatencySec) || llmLatencySec < 0.0) {
                throw new IllegalArgumentException("llmLatencySec must be finite and >= 0");
            }
            Objects.requireNonNull(timezone, "timezone must not be null");
            if (humanBaselineSessionCapSec <= 0L) {
                throw new IllegalArgumentException("humanBaselineSessionCapSec must be positive");
            }
            if (excludedSpanMs < 0L) {
                throw new IllegalArgumentException("excludedSpanMs must be non-negative");
            }
            if (sessionGapSec < 0L) {
                throw new IllegalArgumentException("sessionGapSec must be non-negative");
            }
        }

        public static SimulationConfig defaults() {
            return new SimulationConfig(
                    3.0, 42L, ZoneId.of("+03:00"), null, DEFAULT_HUMAN_SESSION_CAP_SEC, true, false, 0L, 0L);
        }

        public SimulationConfig withDwellOverride(TurnPacingClassifier.Level nextOverride) {
            return new SimulationConfig(
                    llmLatencySec,
                    seed,
                    timezone,
                    nextOverride,
                    humanBaselineSessionCapSec,
                    overlapInChatTyping,
                    includeNonAutonomous,
                    excludedSpanMs,
                    sessionGapSec);
        }

        public SimulationConfig withSeed(long nextSeed) {
            return new SimulationConfig(
                    llmLatencySec,
                    nextSeed,
                    timezone,
                    dwellOverride,
                    humanBaselineSessionCapSec,
                    overlapInChatTyping,
                    includeNonAutonomous,
                    excludedSpanMs,
                    sessionGapSec);
        }
    }

    private record ScenarioSpec(String label, TurnPacingClassifier.Level dwellOverride) {
        static ScenarioSpec fromConfig(SimulationConfig config) {
            String label = config.dwellOverride() == null
                    ? "baseline"
                    : "dwell=" + config.dwellOverride().name().toLowerCase();
            return new ScenarioSpec(label, config.dwellOverride());
        }
    }

    private record ResolvedContact(ContactTrace contact, ResolvedPolicy policy) {}

    private record ReplyBubble(String text, int charLen, boolean endsWithQuestion) {}

    private record PeerEvent(
            Instant arrival, String text, String mediaType, int charLen, List<ReplyBubble> followingReplyBubbles) {}

    private record SettledBurst(
            List<PeerEvent> events,
            Instant firstArrival,
            Instant lastArrival,
            Instant settledAt,
            int nextIdx) {}

    record OnlineInterval(long startMs, long endMs) {}

    private static final class MetricAccumulator {
        int simulatedTurns;
        int inChatTurns;
        int warmTurns;
        int coldTurns;
        int quietClampedTurns;
        final List<Double> burstSettleLatencySec = new ArrayList<>();
        final List<Double> timeToReadSec = new ArrayList<>();
        final List<Double> timeToFirstReplySec = new ArrayList<>();
        final List<Double> inChatDwellSec = new ArrayList<>();
    }

    private static final class ProfileAccumulator {
        final String profile;
        int chats;
        final MetricAccumulator metrics = new MetricAccumulator();

        ProfileAccumulator(String profile) {
            this.profile = profile;
        }

        ProfileMetrics toMetrics() {
            return new ProfileMetrics(
                    profile,
                    chats,
                    metrics.simulatedTurns,
                    QuantileStats.fromValues(metrics.burstSettleLatencySec),
                    QuantileStats.fromValues(metrics.timeToReadSec),
                    QuantileStats.fromValues(metrics.timeToFirstReplySec),
                    QuantileStats.fromValues(metrics.inChatDwellSec));
        }
    }

    private record ScenarioExecution(
            String label,
            int simulatedTurns,
            double onlineDutyCycle,
            long spanMs,
            long maxEndMs,
            QuantileStats burstSettleLatencySec,
            QuantileStats timeToReadSec,
            QuantileStats timeToFirstReplySec,
            QuantileStats inChatDwellSec,
            List<Double> rawReplyDelaysSec,
            int inChatTurns,
            int warmTurns,
            int coldTurns,
            int quietClampedTurns,
            List<ProfileMetrics> perProfile,
            List<ChatTrace> chatTraces) {

        ScenarioResult toResult() {
            return new ScenarioResult(
                    label,
                    simulatedTurns,
                    onlineDutyCycle,
                    burstSettleLatencySec,
                    timeToReadSec,
                    timeToFirstReplySec,
                    inChatDwellSec,
                    perProfile);
        }

        ScenarioTrace toTrace() {
            return new ScenarioTrace(label, simulatedTurns, onlineDutyCycle, chatTraces);
        }
    }
}
