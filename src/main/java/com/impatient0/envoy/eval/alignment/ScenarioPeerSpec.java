package com.impatient0.envoy.eval.alignment;

import java.util.List;

/**
 * Beat-anchored peer roleplay section ({@code peer}) of an {@link AlignmentScenario} fixture (ADR 0023 §2–§3).
 */
public record ScenarioPeerSpec(
        String persona,
        String language,
        List<String> openingBurst,
        List<PeerBeat> beats) {

    public ScenarioPeerSpec {
        if (persona == null || persona.isBlank()) {
            throw new IllegalArgumentException("peer.persona must not be blank");
        }
        language = (language == null || language.isBlank()) ? "English" : language.strip();
        openingBurst = openingBurst == null ? List.of() : List.copyOf(openingBurst);
        beats = beats == null ? List.of() : List.copyOf(beats);
    }

    public record PeerBeat(
            String id,
            String triggerCondition,
            String goal,
            int maxPushes,
            boolean stopAfter) {

        public PeerBeat {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("peer.beats[].id must not be blank");
            }
            triggerCondition = triggerCondition == null ? "" : triggerCondition.strip();
            if (goal == null || goal.isBlank()) {
                throw new IllegalArgumentException("peer.beats[].goal must not be blank for beat " + id);
            }
            if (maxPushes < 1 || maxPushes > 6) {
                throw new IllegalArgumentException("peer.beats[].max_pushes must be in 1..6 for beat " + id);
            }
        }
    }
}
