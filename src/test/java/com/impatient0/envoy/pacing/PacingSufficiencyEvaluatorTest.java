package com.impatient0.envoy.pacing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.pacing.PacingSufficiencyEvaluator.SufficiencyReport;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import org.junit.jupiter.api.Test;

class PacingSufficiencyEvaluatorTest {

    private final PacingSufficiencyEvaluator evaluator = new PacingSufficiencyEvaluator();

    @Test
    void enforcesExactThresholdsPerTier() {
        // Contact: <15 insufficient, 15..39 low_confidence, >=40 good
        SufficiencyReport cIns = evaluator.evaluate(ScopeType.CHAT, 1, 14);
        assertThat(cIns.level()).isEqualTo(PacingSufficiencyEvaluator.LEVEL_INSUFFICIENT);
        assertThat(cIns.autoFitRecommended()).isFalse();
        assertThat(cIns.warningMessage()).contains("Insufficient data");

        SufficiencyReport cLow = evaluator.evaluate(ScopeType.CHAT, 1, 15);
        assertThat(cLow.level()).isEqualTo(PacingSufficiencyEvaluator.LEVEL_LOW_CONFIDENCE);
        assertThat(cLow.autoFitRecommended()).isTrue();
        assertThat(cLow.warningMessage()).contains("Low confidence");

        assertThat(evaluator.evaluate(ScopeType.CHAT, 1, 39).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_LOW_CONFIDENCE);

        SufficiencyReport cGood = evaluator.evaluate(ScopeType.CHAT, 1, 40);
        assertThat(cGood.level()).isEqualTo(PacingSufficiencyEvaluator.LEVEL_GOOD);
        assertThat(cGood.autoFitRecommended()).isTrue();
        assertThat(cGood.warningMessage()).isNull();

        // Primary Profile: <2 chats or <30 pairs -> insufficient; 2-3 chats or 30-79 pairs -> low_confidence; >=4 & >=80 -> good
        assertThat(evaluator.evaluate(ScopeType.PRIMARY_PROFILE, 1, 100).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_INSUFFICIENT);
        assertThat(evaluator.evaluate(ScopeType.PRIMARY_PROFILE, 2, 29).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_INSUFFICIENT);
        assertThat(evaluator.evaluate(ScopeType.PRIMARY_PROFILE, 2, 30).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_LOW_CONFIDENCE);
        assertThat(evaluator.evaluate(ScopeType.PRIMARY_PROFILE, 3, 100).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_LOW_CONFIDENCE);
        assertThat(evaluator.evaluate(ScopeType.PRIMARY_PROFILE, 4, 79).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_LOW_CONFIDENCE);
        assertThat(evaluator.evaluate(ScopeType.PRIMARY_PROFILE, 4, 80).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_GOOD);

        // Global Defaults: <3 chats or <60 pairs -> insufficient; 3-5 chats or 60-149 pairs -> low_confidence; >=6 & >=150 -> good
        assertThat(evaluator.evaluate(ScopeType.DEFAULTS, 2, 200).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_INSUFFICIENT);
        assertThat(evaluator.evaluate(ScopeType.DEFAULTS, 3, 59).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_INSUFFICIENT);
        assertThat(evaluator.evaluate(ScopeType.DEFAULTS, 3, 60).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_LOW_CONFIDENCE);
        assertThat(evaluator.evaluate(ScopeType.DEFAULTS, 5, 200).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_LOW_CONFIDENCE);
        SufficiencyReport globalLowChatsOnly = evaluator.evaluate(ScopeType.DEFAULTS, 4, 187);
        assertThat(globalLowChatsOnly.level()).isEqualTo(PacingSufficiencyEvaluator.LEVEL_LOW_CONFIDENCE);
        assertThat(globalLowChatsOnly.warningMessage())
                .contains("4 chats; global recommends ≥ 6 chats")
                .doesNotContain("187");

        SufficiencyReport globalLowPairsOnly = evaluator.evaluate(ScopeType.DEFAULTS, 6, 149);
        assertThat(globalLowPairsOnly.level()).isEqualTo(PacingSufficiencyEvaluator.LEVEL_LOW_CONFIDENCE);
        assertThat(globalLowPairsOnly.warningMessage())
                .contains("149 clean reply pairs; global recommends ≥ 150 pairs")
                .doesNotContain("6 chats");

        assertThat(evaluator.evaluate(ScopeType.DEFAULTS, 6, 150).level())
                .isEqualTo(PacingSufficiencyEvaluator.LEVEL_GOOD);

        assertThatThrownBy(() -> evaluator.evaluate(ScopeType.MODIFIER, 2, 50))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
