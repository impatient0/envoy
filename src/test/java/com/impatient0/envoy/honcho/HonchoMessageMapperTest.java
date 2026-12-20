package com.impatient0.envoy.honcho;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.testsupport.McpFixtures;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HonchoMessageMapperTest {

    private final HonchoPeerIdResolver peerIdResolver = new HonchoPeerIdResolver();

    @Test
    void resolvesZeroAdminPeerIdsWithinHonchoRegexAndLengthBounds() {
        assertThat(peerIdResolver.resolveContactPeerId(101L, null)).isEqualTo("tg_101");
        assertThat(peerIdResolver.resolveContactPeerId(101L, "   ")).isEqualTo("tg_101");
        assertThat(peerIdResolver.resolveContactPeerId(101L, "alice_ext-01")).isEqualTo("alice_ext-01");
        assertThat(peerIdResolver.resolveContactPeerId(101L, " @alice.work/1 ")).isEqualTo("_alice_work_1");
        assertThat(peerIdResolver.resolveContactPeerId(101L, "???")).isEqualTo("tg_101");
        assertThat(peerIdResolver.resolveContactPeerId(101L, "a".repeat(600))).hasSize(512);
        assertThat(peerIdResolver.sessionId(101L)).isEqualTo("tg_dm_101");
    }

    @Test
    void mapsDeduplicatedThreePeerTopologyForActiveAndObserveOnlyModes() {
        HonchoProperties props = new HonchoProperties();
        HonchoMessageMapper mapper = new HonchoMessageMapper(props, peerIdResolver);

        Map<String, HonchoApiModels.PeerConfig> activeConfig = mapper.threePeerSessionConfig("alice_ext", true);
        assertThat(activeConfig.get("alice_ext")).isEqualTo(new HonchoApiModels.PeerConfig(true, true));
        assertThat(activeConfig.get("owner")).isEqualTo(new HonchoApiModels.PeerConfig(true, false));
        assertThat(activeConfig.get("envoy_proxy")).isEqualTo(new HonchoApiModels.PeerConfig(false, false));

        Map<String, HonchoApiModels.PeerConfig> observeOnlyConfig = mapper.threePeerSessionConfig("alice_ext", false);
        assertThat(observeOnlyConfig.get("alice_ext")).isEqualTo(new HonchoApiModels.PeerConfig(true, false));
        assertThat(observeOnlyConfig.get("owner")).isEqualTo(new HonchoApiModels.PeerConfig(true, false));
        assertThat(observeOnlyConfig.get("envoy_proxy")).isEqualTo(new HonchoApiModels.PeerConfig(false, false));

        MessageRecord peerMsg = msg(1L, false, "peer", "hey!", null, null, null);
        MessageRecord humanMsg = msg(2L, true, "human", "yo manual", null, null, null);
        MessageRecord daemonMsg = msg(3L, true, "daemon", "be there at 7", null, null, null);
        MessageRecord deletedMsg = msg(4L, false, "peer", "deleted", null, null, 1732560099L);

        var mappedPeer = mapper.map(101L, "alice_ext", peerMsg, null).orElseThrow();
        assertThat(mappedPeer.input().peerId()).isEqualTo("alice_ext");
        assertThat(mappedPeer.input().metadata()).containsEntry("chat_id", 101L).containsEntry("msg_id", 1L);

        var mappedHuman = mapper.map(101L, "alice_ext", humanMsg, null).orElseThrow();
        assertThat(mappedHuman.input().peerId()).isEqualTo("owner");

        var mappedDaemon = mapper.map(101L, "alice_ext", daemonMsg, null).orElseThrow();
        assertThat(mappedDaemon.input().peerId()).isEqualTo("envoy_proxy");
        assertThat(mappedDaemon.input().metadata())
                .containsEntry("acting_for", "owner")
                .containsEntry("origin", "daemon")
                .containsEntry("chat_id", 101L)
                .containsEntry("msg_id", 3L);

        assertThat(mapper.map(101L, "alice_ext", deletedMsg, null)).isEmpty();
    }

    @Test
    void rejectsPeerCollisionsFailClosed() {
        HonchoProperties props = new HonchoProperties();
        HonchoMessageMapper mapper = new HonchoMessageMapper(props, peerIdResolver);
        MessageRecord peerMsg = msg(1L, false, "peer", "hey!", null, null, null);

        assertThatThrownBy(() -> mapper.threePeerSessionConfig("owner", true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("contactPeerId")
                .hasMessageContaining("ownerPeerId");
        assertThatThrownBy(() -> mapper.map(101L, "owner", peerMsg, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("contactPeerId")
                .hasMessageContaining("ownerPeerId");
        assertThatThrownBy(() -> mapper.threePeerSessionConfig("envoy_proxy", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("envoyPeerId");
        assertThatThrownBy(() -> mapper.map(101L, "envoy_proxy", peerMsg, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("envoyPeerId");

        HonchoProperties collidingProps = new HonchoProperties();
        collidingProps.setEnvoyPeerId("owner");
        HonchoMessageMapper collidingMapper = new HonchoMessageMapper(collidingProps, peerIdResolver);
        assertThatThrownBy(() -> collidingMapper.threePeerSessionConfig("alice_ext", true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("envoyPeerId");
    }

    @Test
    void enrichesMediaArtifactsAndTruncatesOversizedContent() {
        HonchoProperties props = new HonchoProperties();
        HonchoMessageMapper mapper = new HonchoMessageMapper(props, peerIdResolver);

        Instant now = Instant.parse("2026-11-28T10:00:00Z");
        MessageRecord voice = msg(
                10L, false, "peer", null, "voice", McpFixtures.mediaMetadata(12.4, null, "audio/ogg", null, 4096L), null);
        MediaArtifact artifact = new MediaArtifact(
                101L, 10L, "voice", "audio/ogg", 4096L, 12.4,
                "Running ten minutes late", "upbeat", "Voice note about running late", null, "whisper", now, now);

        var mappedVoice = mapper.map(101L, "tg_101", voice, artifact).orElseThrow();
        assertThat(mappedVoice.input().content())
                .contains("[media: voice 12s]")
                .contains("[transcript] Running ten minutes late (tone: upbeat)")
                .contains("[media_summary] Voice note about running late");

        MessageRecord huge = msg(11L, false, "peer", "x".repeat(30_000), null, null, null);
        var mappedHuge = mapper.map(101L, "tg_101", huge, null).orElseThrow();
        assertThat(mappedHuge.input().content().length()).isLessThanOrEqualTo(25_000);
        assertThat(mappedHuge.input().content()).endsWith("...[truncated]");
    }

    private static MessageRecord msg(
            long msgId,
            boolean outgoing,
            String origin,
            String text,
            String mediaType,
            MediaMetadata meta,
            Long deletedAt) {
        return new MessageRecord(
                101L,
                msgId,
                1L,
                outgoing,
                origin,
                text,
                mediaType,
                meta,
                null,
                1732560000L + msgId,
                null,
                deletedAt,
                List.of(),
                1732560000L + msgId);
    }
}
