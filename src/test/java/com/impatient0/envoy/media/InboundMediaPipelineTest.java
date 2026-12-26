package com.impatient0.envoy.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.MediaFixtures;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class InboundMediaPipelineTest {

    private static final Instant NOW = Instant.parse("2026-11-30T01:00:00Z");

    private final PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
    private final PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalog);
    private final InboundMediaPipeline pipeline = MediaFixtures.stubInboundMediaPipeline(
            new MediaPolicyEvaluator(), new MediaProperties(), Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void softStallMediaCueExplicitlyInstructsNonEmptySoftStallBubblesMidChat() throws Exception {
        ResolvedPolicy friendPolicy = resolver.resolve(9101L, List.of("friend"));
        MessageRecord largeVideo = mediaMsg(
                9101L,
                55L,
                "video",
                McpFixtures.mediaMetadata(180.0, "clip.mp4", "video/mp4", null, 80_000_000L));

        InboundMediaPipeline.TurnMediaPlan plan = pipeline.processTurnMedia(
                new InboundMediaPipeline.TurnMediaInput(
                        9101L,
                        friendPolicy,
                        "http://tg-cadence:8765/mcp/dialog",
                        "tok",
                        List.of(largeVideo),
                        List.of(largeVideo),
                        true,
                        true,
                        1));

        assertThat(plan.shouldShortCircuitPreLlm()).isFalse();
        assertThat(plan.pendingSoftStallEscalation()).isNotNull();
        assertThat(plan.pendingSoftStallEscalation().reason()).isEqualTo("large_video");
        assertThat(plan.mediaGateNotices()).hasSize(1);
        assertThat(plan.mediaGateNotices().getFirst())
                .contains("[media_gate: escalate reason=large_video msg_id=55")
                .contains("active/recently in chat")
                .contains("non-empty soft_stall_bubbles array")
                .contains("do NOT leave soft_stall_bubbles empty");
    }

    @Test
    void nonVisionPhotoMidChatWithZeroUnreadEmitsExplicitSoftStallCue() throws Exception {
        ResolvedPolicy clientPolicy = resolver.resolve(9102L, List.of("client"));
        MessageRecord photo = mediaMsg(
                9102L,
                56L,
                "photo",
                McpFixtures.mediaMetadata(null, "chart.jpg", "image/jpeg", null, 50_000L));

        InboundMediaPipeline.TurnMediaPlan plan = pipeline.processTurnMedia(
                new InboundMediaPipeline.TurnMediaInput(
                        9102L,
                        clientPolicy,
                        "http://tg-cadence:8765/mcp/dialog",
                        "tok",
                        List.of(photo),
                        List.of(photo),
                        false,
                        false,
                        0));

        assertThat(plan.shouldShortCircuitPreLlm()).isFalse();
        assertThat(plan.pendingSoftStallEscalation()).isNotNull();
        assertThat(plan.pendingSoftStallEscalation().reason()).isEqualTo("vision_unsupported");
        assertThat(plan.mediaGateNotices()).singleElement().asString()
                .contains("[media_gate: escalate reason=vision_unsupported msg_id=56")
                .contains("non-empty soft_stall_bubbles array")
                .contains("do NOT leave soft_stall_bubbles empty");
    }

    @Test
    void coldStartUnreadMediaWithoutRecentlyInChatShortCircuitsPreLlmWithoutSoftStallCue() throws Exception {
        ResolvedPolicy friendPolicy = resolver.resolve(9103L, List.of("friend"));
        MessageRecord largeVideo = mediaMsg(
                9103L,
                57L,
                "video",
                McpFixtures.mediaMetadata(180.0, "clip.mp4", "video/mp4", null, 80_000_000L));

        InboundMediaPipeline.TurnMediaPlan plan = pipeline.processTurnMedia(
                new InboundMediaPipeline.TurnMediaInput(
                        9103L,
                        friendPolicy,
                        "http://tg-cadence:8765/mcp/dialog",
                        "tok",
                        List.of(largeVideo),
                        List.of(largeVideo),
                        true,
                        false,
                        1));

        assertThat(plan.shouldShortCircuitPreLlm()).isTrue();
        assertThat(plan.preLlmSilentEscalation()).isNotNull();
        assertThat(plan.preLlmSilentEscalation().reason()).isEqualTo("large_video");
        assertThat(plan.mediaGateNotices()).isEmpty();
    }

    @Test
    void noopProcessorReturnsEmptyPlanAndRejectsNullInput() throws Exception {
        ResolvedPolicy friendPolicy = resolver.resolve(9104L, List.of("friend"));
        MessageRecord largeVideo = mediaMsg(
                9104L,
                58L,
                "video",
                McpFixtures.mediaMetadata(180.0, "clip.mp4", "video/mp4", null, 80_000_000L));
        TurnMediaProcessor noop = TurnMediaProcessor.noop();

        InboundMediaPipeline.TurnMediaPlan plan = noop.processTurnMedia(
                new InboundMediaPipeline.TurnMediaInput(
                        9104L,
                        friendPolicy,
                        "http://tg-cadence:8765/mcp/dialog",
                        "tok",
                        List.of(largeVideo),
                        List.of(largeVideo),
                        true,
                        true,
                        1));

        assertThat(plan).isEqualTo(InboundMediaPipeline.TurnMediaPlan.empty());
        assertThat(plan.shouldShortCircuitPreLlm()).isFalse();
        assertThat(plan.pendingSoftStallEscalation()).isNull();
        assertThatThrownBy(() -> noop.processTurnMedia(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("input");
    }

    private static MessageRecord mediaMsg(
            long chatId, long msgId, String mediaType, MediaMetadata meta) {
        return new MessageRecord(
                chatId,
                msgId,
                chatId,
                false,
                "peer",
                null,
                mediaType,
                meta,
                null,
                NOW.getEpochSecond(),
                null,
                null,
                List.of(),
                NOW.getEpochSecond());
    }
}
