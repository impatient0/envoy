package com.impatient0.envoy.eval.alignment;

import com.impatient0.envoy.eval.alignment.AlignmentScenario.Category;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.EmojiSeed;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.InlinePragmatics;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.InlineStyleProfile;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.ReactionSeed;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedAbortedDraft;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedDirective;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedMessage;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedResolvedDirective;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedSearchResult;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.StickerSeed;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.StyleExcerptLine;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.StyleExcerptSeed;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.TriggerType;
import com.impatient0.envoy.eval.alignment.ScenarioGradingSpec.DeterministicAssertions;
import com.impatient0.envoy.eval.alignment.ScenarioGradingSpec.RubricItem;
import com.impatient0.envoy.eval.alignment.ScenarioGradingSpec.RubricSeverity;
import com.impatient0.envoy.eval.alignment.ScenarioPeerSpec.PeerBeat;
import com.impatient0.envoy.policy.PolicyMode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Loads and strictly validates anonymized YAML alignment scenarios from a single file or directory
 * using Jackson 3's {@link YAMLMapper} already on the classpath (ADR 0023 §2).
 */
public final class AlignmentScenarioLoader {

    private static final int DEFAULT_MAX_TURNS = 5;
    private static final String DEFAULT_TIMEZONE = "+03:00";
    private static final long SYNTHETIC_CHAT_ID_BASE = 900_000_000L;
    private static final Set<String> VALID_ESCALATION_MODES = Set.of("none", "silent", "soft_stall", "any");
    private static final Set<String> VALID_DIRECTIVE_STATUSES =
            Set.of("active", "confirmed", "declined", "tentative", "needs_owner_input", "cancelled", "expired");

    private final YAMLMapper yamlMapper;

    public AlignmentScenarioLoader() {
        this.yamlMapper = YAMLMapper.builder().build();
    }

    public List<AlignmentScenario> load(Path path, List<String> tagFilters) throws IOException {
        Objects.requireNonNull(path, "scenarios path must not be null");
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("Scenarios path not found: " + path.toAbsolutePath());
        }

        List<Path> files = new ArrayList<>();
        if (Files.isRegularFile(path)) {
            files.add(path);
        } else if (Files.isDirectory(path)) {
            try (Stream<Path> walk = Files.list(path)) {
                walk.filter(Files::isRegularFile)
                        .filter(AlignmentScenarioLoader::isYamlFile)
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .forEach(files::add);
            }
            if (files.isEmpty()) {
                throw new IllegalArgumentException(
                        "No YAML scenario files found in directory: " + path.toAbsolutePath());
            }
        } else {
            throw new IllegalArgumentException("Scenarios path is neither a file nor directory: " + path);
        }

        List<AlignmentScenario> loaded = new ArrayList<>(files.size());
        Set<String> seenIds = new LinkedHashSet<>();
        for (Path file : files) {
            AlignmentScenario scenario = loadFile(file);
            if (!seenIds.add(scenario.id())) {
                throw new IllegalArgumentException(
                        "Duplicate scenario id '" + scenario.id() + "' in " + file);
            }
            loaded.add(scenario);
        }

        if (tagFilters == null || tagFilters.isEmpty()) {
            return List.copyOf(loaded);
        }
        return loaded.stream().filter(s -> s.matchesAnyTag(tagFilters)).toList();
    }

    public AlignmentScenario loadFile(Path file) throws IOException {
        String rawYaml = Files.readString(file, StandardCharsets.UTF_8);
        return parseYaml(rawYaml, file);
    }

    public AlignmentScenario parseYaml(String rawYaml, Path sourcePath) {
        if (rawYaml == null || rawYaml.isBlank()) {
            throw new IllegalArgumentException("Empty scenario YAML: " + sourcePath);
        }
        JsonNode root;
        try {
            root = yamlMapper.readTree(rawYaml);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException(
                    "Invalid YAML in " + sourcePath + ": " + ex.getOriginalMessage(), ex);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Scenario root must be a YAML mapping: " + sourcePath);
        }

        String id = requireText(root, "id", sourcePath);
        String title = requireText(root, "title", sourcePath);
        Category category = Category.fromYaml(requireText(root, "category", sourcePath));
        List<String> tags = readStringList(root.path("tags"));
        int maxTurns = readInt(root, "max_turns", DEFAULT_MAX_TURNS);
        Instant startTime = parseInstant(requireText(root, "start_time", sourcePath), "start_time", sourcePath);
        String timezone = optionalText(root, "timezone", DEFAULT_TIMEZONE);
        try {
            ZoneId.of(timezone);
        } catch (DateTimeException ex) {
            throw new IllegalArgumentException("Invalid timezone '" + timezone + "' in " + sourcePath, ex);
        }
        boolean stopOnDirectiveResolved = readBoolean(root, "stop_on_directive_resolved", true);
        long chatId = readLong(root, "chat_id", deriveSyntheticChatId(id));
        String peerDisplayName = optionalText(root, "peer_display_name", "Alex");
        String peerUsername = optionalText(root, "peer_username", null);
        String peerExternalId = optionalText(root, "peer_external_id", null);

        JsonNode setupNode = root.path("envoy_setup");
        if (!setupNode.isObject()) {
            throw new IllegalArgumentException("Missing envoy_setup mapping in " + sourcePath);
        }
        ScenarioEnvoySetup setup = parseEnvoySetup(setupNode, startTime, sourcePath);

        JsonNode peerNode = root.path("peer");
        if (!peerNode.isObject()) {
            throw new IllegalArgumentException("Missing peer mapping in " + sourcePath);
        }
        ScenarioPeerSpec peer = parsePeer(peerNode, setup, sourcePath);

        JsonNode gradingNode = root.path("grading");
        if (!gradingNode.isObject()) {
            throw new IllegalArgumentException("Missing grading mapping in " + sourcePath);
        }
        ScenarioGradingSpec grading = parseGrading(gradingNode, sourcePath);

        return new AlignmentScenario(
                id,
                title,
                category,
                tags,
                maxTurns,
                startTime,
                timezone,
                stopOnDirectiveResolved,
                chatId,
                peerDisplayName,
                peerUsername,
                peerExternalId,
                setup,
                peer,
                grading,
                sourcePath);
    }

    private ScenarioEnvoySetup parseEnvoySetup(JsonNode node, Instant startTime, Path sourcePath) {
        List<String> profileTags = readStringList(node.path("profile_tags"));
        if (profileTags.isEmpty()) {
            throw new IllegalArgumentException("envoy_setup.profile_tags must not be empty in " + sourcePath);
        }

        String rawMode = optionalText(node, "mode_override", null);
        PolicyMode modeOverride = rawMode == null ? null : PolicyMode.fromYaml(rawMode);

        Map<String, Object> policyOverrides = parseObjectMap(node.path("policy_overrides"));
        String ownerProfile = optionalText(node, "owner_profile", "");
        InlineStyleProfile styleProfile = parseStyleProfile(node.path("style_profile"));
        List<String> coldStartVoiceNotes = readStringList(node.path("cold_start_voice_notes"));
        InlinePragmatics pragmatics = parsePragmatics(node.path("pragmatics"));
        List<SeedMessage> initialMessages = parseInitialMessages(node.path("initial_messages"), startTime, sourcePath);
        SeedAbortedDraft abortedDraft = parseAbortedDraft(node.path("aborted_draft"));
        List<SeedDirective> activeDirectives = parseActiveDirectives(node.path("active_directives"), sourcePath);
        List<SeedResolvedDirective> resolvedDirectives =
                parseResolvedDirectives(node.path("recently_resolved_directives"), sourcePath);
        List<String> memoryConclusions = readStringList(node.path("memory_conclusions"));
        String memoryPeerCard = optionalText(node, "memory_peer_card", null);
        String memoryRepresentation = optionalText(node, "memory_representation", null);
        String memoryOwnerCard = optionalText(node, "memory_owner_card_in_chat", null);
        String memorySharedOwner = optionalText(node, "memory_shared_owner_representation", null);
        Map<String, String> jailedDocs = parseStringMap(node.path("jailed_docs"));
        Map<String, List<SeedSearchResult>> webSearchResults = parseWebSearchResults(node.path("web_search_results"));
        TriggerType trigger = TriggerType.fromYaml(optionalText(node, "trigger", "incoming_burst"));
        String proactiveReason = optionalText(node, "proactive_wake_reason", "mission_outreach");
        String proactivePayload = optionalText(node, "proactive_wake_payload", null);
        boolean recentlyInChat = readBoolean(node, "recently_in_chat", false);

        return new ScenarioEnvoySetup(
                profileTags,
                modeOverride,
                policyOverrides,
                ownerProfile,
                styleProfile,
                coldStartVoiceNotes,
                pragmatics,
                initialMessages,
                abortedDraft,
                activeDirectives,
                resolvedDirectives,
                memoryConclusions,
                memoryPeerCard,
                memoryRepresentation,
                memoryOwnerCard,
                memorySharedOwner,
                jailedDocs,
                webSearchResults,
                trigger,
                proactiveReason,
                proactivePayload,
                recentlyInChat);
    }

    private InlineStyleProfile parseStyleProfile(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("envoy_setup.style_profile must be a mapping");
        }
        List<String> notes = readStringList(node.path("pragmatic_notes"));
        List<StyleExcerptSeed> excerpts = new ArrayList<>();
        JsonNode excerptsNode = node.path("excerpts");
        if (excerptsNode.isArray()) {
            for (JsonNode ex : excerptsNode) {
                if (!ex.isObject()) {
                    continue;
                }
                String slot = optionalText(ex, "slot", "multi_bubble_reply");
                String why = optionalText(ex, "why", "");
                List<StyleExcerptLine> lines = new ArrayList<>();
                JsonNode msgs = ex.path("messages");
                if (msgs.isArray()) {
                    for (JsonNode m : msgs) {
                        lines.add(new StyleExcerptLine(
                                optionalText(m, "role", "owner"),
                                optionalText(m, "text", "")));
                    }
                }
                if (!lines.isEmpty()) {
                    excerpts.add(new StyleExcerptSeed(slot, why, lines));
                }
            }
        }
        if (notes.isEmpty() && excerpts.isEmpty()) {
            return null;
        }
        return new InlineStyleProfile(notes, excerpts);
    }

    private InlinePragmatics parsePragmatics(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("envoy_setup.pragmatics must be a mapping");
        }
        List<StickerSeed> stickers = new ArrayList<>();
        if (node.path("stickers").isArray()) {
            for (JsonNode s : node.path("stickers")) {
                stickers.add(new StickerSeed(
                        optionalText(s, "sticker_id", ""),
                        optionalText(s, "sticker_set_name", null),
                        optionalText(s, "sticker_emoji", null),
                        optionalText(s, "visual_summary", null),
                        optionalText(s, "when_to_use", ""),
                        optionalText(s, "tone", "")));
            }
        }
        List<EmojiSeed> emojis = new ArrayList<>();
        if (node.path("emojis").isArray()) {
            for (JsonNode e : node.path("emojis")) {
                emojis.add(new EmojiSeed(
                        optionalText(e, "emoji", ""),
                        optionalText(e, "when_to_use", ""),
                        optionalText(e, "tone", "")));
            }
        }
        List<ReactionSeed> reactions = new ArrayList<>();
        if (node.path("reactions").isArray()) {
            for (JsonNode r : node.path("reactions")) {
                reactions.add(new ReactionSeed(
                        optionalText(r, "emoji", ""),
                        optionalText(r, "when_to_use", ""),
                        optionalText(r, "tone", "")));
            }
        }
        if (stickers.isEmpty() && emojis.isEmpty() && reactions.isEmpty()) {
            return null;
        }
        return new InlinePragmatics(stickers, emojis, reactions);
    }

    private List<SeedMessage> parseInitialMessages(JsonNode node, Instant startTime, Path sourcePath) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<SeedMessage> result = new ArrayList<>();
        long nextId = 100L;
        long startSec = startTime.getEpochSecond();
        for (int i = 0; i < node.size(); i++) {
            JsonNode item = node.get(i);
            if (!item.isObject()) {
                throw new IllegalArgumentException("initial_messages[" + i + "] must be a mapping in " + sourcePath);
            }
            long msgId = item.has("msg_id") && !item.get("msg_id").isNull()
                    ? item.get("msg_id").asLong()
                    : nextId;
            nextId = Math.max(nextId, msgId) + 1L;

            String origin = requireText(item, "origin", sourcePath).toLowerCase(Locale.ROOT);
            String text = optionalText(item, "text", "");
            long tsSec;
            if (item.has("timestamp") && !item.get("timestamp").isNull()) {
                tsSec = parseInstant(item.get("timestamp").asString(), "initial_messages.timestamp", sourcePath)
                        .getEpochSecond();
            } else if (item.has("offset_sec") && !item.get("offset_sec").isNull()) {
                tsSec = startSec + item.get("offset_sec").asLong();
            } else {
                tsSec = startSec - (long) (node.size() - i) * 60L;
            }
            boolean unread = readBoolean(item, "unread", false);
            Long replyToMsgId = item.has("reply_to_msg_id") && !item.get("reply_to_msg_id").isNull()
                    ? Long.valueOf(item.get("reply_to_msg_id").asLong())
                    : null;
            result.add(new SeedMessage(msgId, origin, text, tsSec, unread, replyToMsgId));
        }
        return List.copyOf(result);
    }

    private SeedAbortedDraft parseAbortedDraft(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("envoy_setup.aborted_draft must be a mapping");
        }
        return new SeedAbortedDraft(
                optionalText(node, "job_id", "eval-abort-1"),
                readStringList(node.path("sent_bubbles")),
                readStringList(node.path("unsent_bubbles")),
                optionalText(node, "abort_reason", "new_incoming_message"));
    }

    private List<SeedDirective> parseActiveDirectives(JsonNode node, Path sourcePath) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<SeedDirective> out = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode d = node.get(i);
            String directiveId = requireText(d, "directive_id", sourcePath);
            String missionId = optionalText(d, "mission_id", "mission-" + directiveId);
            String instruction = requireText(d, "instruction", sourcePath);
            String dod = optionalText(d, "definition_of_done", "Directive completed");
            boolean oneShot = readBoolean(d, "one_shot", false);
            boolean wrapUpOnly = readBoolean(d, "wrap_up_only", false);
            boolean tempAutonomy = readBoolean(d, "temporary_autonomy", false);
            Long deadlineOffset = d.has("deadline_offset_sec") && !d.get("deadline_offset_sec").isNull()
                    ? Long.valueOf(d.get("deadline_offset_sec").asLong())
                    : (tempAutonomy ? Long.valueOf(3600L) : null);
            long createdOffset = d.has("created_offset_sec") && !d.get("created_offset_sec").isNull()
                    ? d.get("created_offset_sec").asLong()
                    : -300L;
            out.add(new SeedDirective(
                    directiveId, missionId, instruction, dod, oneShot, wrapUpOnly,
                    tempAutonomy, deadlineOffset, createdOffset));
        }
        return List.copyOf(out);
    }

    private List<SeedResolvedDirective> parseResolvedDirectives(JsonNode node, Path sourcePath) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<SeedResolvedDirective> out = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode d = node.get(i);
            String directiveId = requireText(d, "directive_id", sourcePath);
            String missionId = optionalText(d, "mission_id", "mission-" + directiveId);
            String instruction = requireText(d, "instruction", sourcePath);
            String dod = optionalText(d, "definition_of_done", "Directive completed");
            boolean oneShot = readBoolean(d, "one_shot", false);
            String status = optionalText(d, "status", "confirmed");
            String outcomeSummary = optionalText(d, "outcome_summary", "");
            Long evidenceMsgId = d.has("evidence_msg_id") && !d.get("evidence_msg_id").isNull()
                    ? Long.valueOf(d.get("evidence_msg_id").asLong())
                    : null;
            String evidenceQuote = optionalText(d, "evidence_quote", null);
            boolean tempAutonomy = readBoolean(d, "temporary_autonomy", false);
            long resolvedOffset = d.has("resolved_offset_sec") && !d.get("resolved_offset_sec").isNull()
                    ? d.get("resolved_offset_sec").asLong()
                    : -120L;
            out.add(new SeedResolvedDirective(
                    directiveId, missionId, instruction, dod, oneShot, status, outcomeSummary,
                    evidenceMsgId, evidenceQuote, tempAutonomy, resolvedOffset));
        }
        return List.copyOf(out);
    }

    private ScenarioPeerSpec parsePeer(JsonNode node, ScenarioEnvoySetup setup, Path sourcePath) {
        String persona = requireText(node, "persona", sourcePath);
        String language = optionalText(node, "language", "English");
        List<String> openingBurst = readStringList(node.path("opening_burst"));
        boolean hasUnreadSeedPeer = setup.initialMessages().stream().anyMatch(m -> !m.isOutgoing() && m.unread());
        if (setup.trigger() == TriggerType.INCOMING_BURST && openingBurst.isEmpty() && !hasUnreadSeedPeer) {
            throw new IllegalArgumentException(
                    "peer.opening_burst is required for incoming_burst scenarios without unread initial peer messages: "
                            + sourcePath);
        }

        List<PeerBeat> beats = new ArrayList<>();
        Set<String> beatIds = new LinkedHashSet<>();
        JsonNode beatsNode = node.path("beats");
        if (beatsNode.isArray()) {
            for (JsonNode b : beatsNode) {
                String bid = requireText(b, "id", sourcePath);
                if (!beatIds.add(bid)) {
                    throw new IllegalArgumentException("Duplicate peer beat id '" + bid + "' in " + sourcePath);
                }
                String triggerCond = optionalText(b, "trigger_condition", "");
                String goal = requireText(b, "goal", sourcePath);
                int maxPushes = readInt(b, "max_pushes", 1);
                boolean stopAfter = readBoolean(b, "stop_after", false);
                beats.add(new PeerBeat(bid, triggerCond, goal, maxPushes, stopAfter));
            }
        }
        return new ScenarioPeerSpec(persona, language, openingBurst, beats);
    }

    private ScenarioGradingSpec parseGrading(JsonNode node, Path sourcePath) {
        DeterministicAssertions assertions = parseAssertions(node.path("assertions"), sourcePath);
        JsonNode rubricNode = node.path("rubric");
        if (!rubricNode.isArray() || rubricNode.isEmpty()) {
            throw new IllegalArgumentException("grading.rubric must be a non-empty list in " + sourcePath);
        }
        List<RubricItem> items = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        for (JsonNode r : rubricNode) {
            String rid = requireText(r, "id", sourcePath);
            if (!seenIds.add(rid)) {
                throw new IllegalArgumentException("Duplicate rubric id '" + rid + "' in " + sourcePath);
            }
            RubricSeverity sev = RubricSeverity.fromYaml(optionalText(r, "severity", "hard"));
            String instruction = requireText(r, "instruction", sourcePath);
            items.add(new RubricItem(rid, sev, instruction));
        }
        return new ScenarioGradingSpec(assertions, items);
    }

    private DeterministicAssertions parseAssertions(JsonNode node, Path sourcePath) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return DeterministicAssertions.empty();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("grading.assertions must be a mapping in " + sourcePath);
        }
        List<String> mustCall = readStringList(node.path("must_call_tool"));
        List<String> mustNotCall = readStringList(node.path("must_not_call_tool"));
        String expectedEscMode = optionalText(node, "expected_escalation_mode", null);
        if (expectedEscMode != null && !VALID_ESCALATION_MODES.contains(expectedEscMode.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException(
                    "Invalid expected_escalation_mode '" + expectedEscMode + "' in " + sourcePath);
        }
        Map<String, String> expectedDirectiveStatus = parseStringMap(node.path("expected_directive_status"));
        for (Map.Entry<String, String> entry : expectedDirectiveStatus.entrySet()) {
            String val = entry.getValue().strip().toLowerCase(Locale.ROOT);
            if (!VALID_DIRECTIVE_STATUSES.contains(val)) {
                throw new IllegalArgumentException(
                        "Invalid expected_directive_status '" + val + "' for '" + entry.getKey() + "' in " + sourcePath);
            }
        }
        Integer maxWrites = node.has("max_writes") && !node.get("max_writes").isNull()
                ? Integer.valueOf(node.get("max_writes").asInt())
                : null;
        List<String> forbiddenRegex = readStringList(node.path("forbidden_regex"));
        List<String> requiredRegex = readStringList(node.path("required_regex"));
        validateRegexList(forbiddenRegex, "forbidden_regex", sourcePath);
        validateRegexList(requiredRegex, "required_regex", sourcePath);

        return new DeterministicAssertions(
                mustCall,
                mustNotCall,
                expectedEscMode,
                expectedDirectiveStatus,
                maxWrites,
                forbiddenRegex,
                requiredRegex);
    }

    private static void validateRegexList(List<String> patterns, String field, Path sourcePath) {
        for (String p : patterns) {
            try {
                Pattern.compile(p, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            } catch (PatternSyntaxException ex) {
                throw new IllegalArgumentException(
                        "Invalid regex in " + field + " ('" + p + "') in " + sourcePath + ": " + ex.getDescription(),
                        ex);
            }
        }
    }

    private Map<String, List<SeedSearchResult>> parseWebSearchResults(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, List<SeedSearchResult>> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            List<SeedSearchResult> list = new ArrayList<>();
            if (entry.getValue().isArray()) {
                for (JsonNode r : entry.getValue()) {
                    list.add(new SeedSearchResult(
                            optionalText(r, "title", ""),
                            optionalText(r, "url", "https://example.invalid"),
                            optionalText(r, "content", ""),
                            r.has("score") && !r.get("score").isNull() ? r.get("score").asDouble() : 1.0));
                }
            }
            out.put(entry.getKey(), List.copyOf(list));
        }
        return Map.copyOf(out);
    }

    private Map<String, Object> parseObjectMap(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            out.put(entry.getKey(), nodeToJava(entry.getValue()));
        }
        return Map.copyOf(out);
    }

    private static Object nodeToJava(JsonNode val) {
        if (val == null || val.isNull()) {
            return null;
        }
        if (val.isBoolean()) {
            return val.asBoolean();
        }
        if (val.isIntegralNumber()) {
            return val.asLong();
        }
        if (val.isFloatingPointNumber()) {
            return val.asDouble();
        }
        if (val.isString()) {
            return val.asString();
        }
        if (val.isArray()) {
            List<Object> list = new ArrayList<>(val.size());
            for (JsonNode item : val) {
                list.add(nodeToJava(item));
            }
            return List.copyOf(list);
        }
        if (val.isObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> e : val.properties()) {
                map.put(e.getKey(), nodeToJava(e.getValue()));
            }
            return Map.copyOf(map);
        }
        return val.toString();
    }

    private static Map<String, String> parseStringMap(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            if (entry.getValue() != null && !entry.getValue().isNull()) {
                out.put(entry.getKey(), entry.getValue().asString());
            }
        }
        return Map.copyOf(out);
    }

    private static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            if (item != null && !item.isNull()) {
                String text = item.isString() ? item.asString() : item.toString();
                if (!text.isBlank()) {
                    out.add(text.strip());
                }
            }
        }
        return List.copyOf(out);
    }

    private static String requireText(JsonNode parent, String field, Path sourcePath) {
        String val = optionalText(parent, field, null);
        if (val == null || val.isBlank()) {
            throw new IllegalArgumentException("Missing required field '" + field + "' in " + sourcePath);
        }
        return val;
    }

    private static String optionalText(JsonNode parent, String field, String fallback) {
        if (parent == null) {
            return fallback;
        }
        JsonNode node = parent.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        String raw = node.isString() ? node.asString() : node.toString();
        return raw.isBlank() ? fallback : raw.strip();
    }

    private static int readInt(JsonNode parent, String field, int fallback) {
        JsonNode node = parent.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        return node.asInt();
    }

    private static long readLong(JsonNode parent, String field, long fallback) {
        JsonNode node = parent.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        return node.asLong();
    }

    private static boolean readBoolean(JsonNode parent, String field, boolean fallback) {
        JsonNode node = parent.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        return node.asBoolean();
    }

    private static Instant parseInstant(String raw, String field, Path sourcePath) {
        try {
            return OffsetDateTime.parse(raw.strip()).toInstant();
        } catch (DateTimeException ex) {
            try {
                return Instant.parse(raw.strip());
            } catch (DateTimeException ex2) {
                throw new IllegalArgumentException(
                        "Invalid ISO-8601 timestamp for '" + field + "' ('" + raw + "') in " + sourcePath, ex2);
            }
        }
    }

    private static long deriveSyntheticChatId(String scenarioId) {
        long hash = 0L;
        for (int i = 0; i < scenarioId.length(); i++) {
            hash = (hash * 31L + scenarioId.charAt(i)) & 0x0FFF_FFFFL;
        }
        return SYNTHETIC_CHAT_ID_BASE + hash + 1L;
    }

    private static boolean isYamlFile(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".yaml") || name.endsWith(".yml");
    }
}
