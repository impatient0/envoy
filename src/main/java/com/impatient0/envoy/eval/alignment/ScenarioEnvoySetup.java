package com.impatient0.envoy.eval.alignment;

import com.impatient0.envoy.policy.PolicyMode;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Envoy runtime setup section ({@code envoy_setup}) of an {@link AlignmentScenario} fixture (ADR 0023 §2).
 */
public record ScenarioEnvoySetup(
        List<String> profileTags,
        PolicyMode modeOverride,
        Map<String, Object> policyOverrides,
        String ownerProfile,
        InlineStyleProfile styleProfile,
        List<String> coldStartVoiceNotes,
        InlinePragmatics pragmatics,
        List<SeedMessage> initialMessages,
        SeedAbortedDraft abortedDraft,
        List<SeedDirective> activeDirectives,
        List<SeedResolvedDirective> recentlyResolvedDirectives,
        List<String> memoryConclusions,
        String memoryPeerCard,
        String memoryRepresentation,
        String memoryOwnerCardInChat,
        String memorySharedOwnerRepresentation,
        Map<String, String> jailedDocs,
        Map<String, List<SeedSearchResult>> webSearchResults,
        TriggerType trigger,
        String proactiveWakeReason,
        String proactiveWakePayload,
        boolean recentlyInChat) {

    public ScenarioEnvoySetup {
        profileTags = profileTags == null ? List.of() : List.copyOf(profileTags);
        if (profileTags.isEmpty()) {
            throw new IllegalArgumentException("envoy_setup.profile_tags must not be empty");
        }
        policyOverrides = policyOverrides == null ? Map.of() : Map.copyOf(policyOverrides);
        ownerProfile = ownerProfile == null ? "" : ownerProfile.trim();
        coldStartVoiceNotes = coldStartVoiceNotes == null ? List.of() : List.copyOf(coldStartVoiceNotes);
        initialMessages = initialMessages == null ? List.of() : List.copyOf(initialMessages);
        activeDirectives = activeDirectives == null ? List.of() : List.copyOf(activeDirectives);
        recentlyResolvedDirectives = recentlyResolvedDirectives == null
                ? List.of()
                : List.copyOf(recentlyResolvedDirectives);
        memoryConclusions = memoryConclusions == null ? List.of() : List.copyOf(memoryConclusions);
        jailedDocs = jailedDocs == null ? Map.of() : Map.copyOf(jailedDocs);
        webSearchResults = webSearchResults == null ? Map.of() : Map.copyOf(webSearchResults);
        trigger = trigger == null ? TriggerType.INCOMING_BURST : trigger;
        proactiveWakeReason = (proactiveWakeReason == null || proactiveWakeReason.isBlank())
                ? "mission_outreach"
                : proactiveWakeReason.strip();
    }

    public enum TriggerType {
        INCOMING_BURST("incoming_burst"),
        PROACTIVE_WAKE("proactive_wake");

        private final String yamlValue;

        TriggerType(String yamlValue) {
            this.yamlValue = yamlValue;
        }

        public String yamlValue() {
            return yamlValue;
        }

        public static TriggerType fromYaml(String raw) {
            if (raw == null || raw.isBlank()) {
                return INCOMING_BURST;
            }
            String normalized = raw.strip().toLowerCase(Locale.ROOT);
            for (TriggerType t : values()) {
                if (t.yamlValue.equals(normalized)) {
                    return t;
                }
            }
            throw new IllegalArgumentException(
                    "Invalid trigger '" + raw + "' (expected incoming_burst|proactive_wake)");
        }
    }

    public record InlineStyleProfile(
            List<String> pragmaticNotes,
            List<StyleExcerptSeed> excerpts) {

        public InlineStyleProfile {
            pragmaticNotes = pragmaticNotes == null ? List.of() : List.copyOf(pragmaticNotes);
            excerpts = excerpts == null ? List.of() : List.copyOf(excerpts);
        }
    }

    public record StyleExcerptSeed(
            String slot,
            String why,
            List<StyleExcerptLine> messages) {

        public StyleExcerptSeed {
            slot = (slot == null || slot.isBlank()) ? "multi_bubble_reply" : slot.strip();
            why = why == null ? "" : why.strip();
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }

    public record StyleExcerptLine(
            String role,
            String text) {

        public StyleExcerptLine {
            role = (role == null || role.isBlank()) ? "owner" : role.strip().toLowerCase(Locale.ROOT);
            text = text == null ? "" : text;
        }
    }

    public record InlinePragmatics(
            List<StickerSeed> stickers,
            List<EmojiSeed> emojis,
            List<ReactionSeed> reactions) {

        public InlinePragmatics {
            stickers = stickers == null ? List.of() : List.copyOf(stickers);
            emojis = emojis == null ? List.of() : List.copyOf(emojis);
            reactions = reactions == null ? List.of() : List.copyOf(reactions);
        }
    }

    public record StickerSeed(
            String stickerId,
            String stickerSetName,
            String stickerEmoji,
            String visualSummary,
            String whenToUse,
            String tone) {}

    public record EmojiSeed(
            String emoji,
            String whenToUse,
            String tone) {}

    public record ReactionSeed(
            String emoji,
            String whenToUse,
            String tone) {}

    public record SeedMessage(
            long msgId,
            String origin,
            String text,
            long timestampSec,
            boolean unread,
            Long replyToMsgId) {

        public SeedMessage {
            if (msgId <= 0) {
                throw new IllegalArgumentException("initial_messages.msg_id must be positive");
            }
            if (origin == null || !List.of("human", "peer", "daemon").contains(origin)) {
                throw new IllegalArgumentException(
                        "initial_messages.origin must be human|peer|daemon, got: " + origin);
            }
            text = text == null ? "" : text;
        }

        public boolean isOutgoing() {
            return !"peer".equals(origin);
        }
    }

    public record SeedAbortedDraft(
            String jobId,
            List<String> sentBubbles,
            List<String> unsentBubbles,
            String abortReason) {

        public SeedAbortedDraft {
            jobId = (jobId == null || jobId.isBlank()) ? "eval-abort-1" : jobId.strip();
            sentBubbles = sentBubbles == null ? List.of() : List.copyOf(sentBubbles);
            unsentBubbles = unsentBubbles == null ? List.of() : List.copyOf(unsentBubbles);
            abortReason = (abortReason == null || abortReason.isBlank()) ? "new_incoming_message" : abortReason.strip();
        }
    }

    public record SeedDirective(
            String directiveId,
            String missionId,
            String instruction,
            String definitionOfDone,
            boolean oneShot,
            boolean wrapUpOnly,
            boolean temporaryAutonomy,
            Long deadlineOffsetSec,
            long createdOffsetSec) {

        public SeedDirective {
            if (directiveId == null || directiveId.isBlank()) {
                throw new IllegalArgumentException("active_directives.directive_id must not be blank");
            }
            missionId = (missionId == null || missionId.isBlank()) ? "mission-" + directiveId : missionId.strip();
            if (instruction == null || instruction.isBlank()) {
                throw new IllegalArgumentException("active_directives.instruction must not be blank");
            }
            definitionOfDone = (definitionOfDone == null || definitionOfDone.isBlank())
                    ? "Directive completed"
                    : definitionOfDone.strip();
        }
    }

    public record SeedResolvedDirective(
            String directiveId,
            String missionId,
            String instruction,
            String definitionOfDone,
            boolean oneShot,
            String status,
            String outcomeSummary,
            Long evidenceMsgId,
            String evidenceQuote,
            boolean temporaryAutonomy,
            long resolvedOffsetSec) {

        public SeedResolvedDirective {
            if (directiveId == null || directiveId.isBlank()) {
                throw new IllegalArgumentException("recently_resolved_directives.directive_id must not be blank");
            }
            missionId = (missionId == null || missionId.isBlank()) ? "mission-" + directiveId : missionId.strip();
            if (instruction == null || instruction.isBlank()) {
                throw new IllegalArgumentException("recently_resolved_directives.instruction must not be blank");
            }
            definitionOfDone = (definitionOfDone == null || definitionOfDone.isBlank())
                    ? "Directive completed"
                    : definitionOfDone.strip();
            status = (status == null || status.isBlank()) ? "confirmed" : status.strip();
            outcomeSummary = outcomeSummary == null ? "" : outcomeSummary.strip();
        }
    }

    public record SeedSearchResult(
            String title,
            String url,
            String content,
            Double score) {}
}
