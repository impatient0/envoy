package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Single asymmetrical micro-pair grounding an authentic owner reply turn ({@code tg-cadence} {@code StyleSampleTurn}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StyleSampleTurn(
        @JsonProperty("peer_prompt") String peerPrompt,
        @JsonProperty("owner_bubbles") List<String> ownerBubbles) {

    public StyleSampleTurn {
        ownerBubbles = ownerBubbles == null ? List.of() : List.copyOf(ownerBubbles);
    }
}
