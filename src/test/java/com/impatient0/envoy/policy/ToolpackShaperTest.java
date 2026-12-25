package com.impatient0.envoy.policy;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.runner.ContactMemoryProvider;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ToolpackShaperTest {

    private final PolicyLoader loader = new PolicyLoader();

    @Test
    void shapesAutonomousFriendToolsSortedAlphabetically() {
        PolicyCatalog catalog = loader.load(Path.of("config/policies.yaml"));
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalog);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(catalog);

        ResolvedPolicy friend = resolver.resolve(101L, List.of("friend"));
        List<String> tools = shaper.shapeTools(friend, true, true, false, true, false);

        assertThat(tools).containsExactly(
                "delete_message",
                "edit_message",
                "escalate_to_owner",
                "mark_as_read",
                "noop",
                "read_chat",
                "recall_memory",
                "search_chat_history",
                "send_message",
                "send_reaction");
        assertThat(tools)
                .doesNotContain("get_job_status", "get_message_media", "leave_chat", "cancel_outbound_jobs", "save_shadow_draft");
    }

    @Test
    void swapsWriteToolsForShadowDraftInShadowDraftMode() {
        PolicyCatalog base = loader.load(Path.of("config/policies.yaml"));
        PolicyCatalog withChatShadow = PolicyFixtures.withChatOverride(
                base,
                101L,
                PolicyFixtures.policyPatchBuilder().mode(PolicyMode.SHADOW_DRAFT).build());
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(withChatShadow);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(withChatShadow);

        ResolvedPolicy overrideShadow = resolver.resolve(101L, List.of("friend"));
        List<String> overrideShadowTools = shaper.shapeTools(overrideShadow, true, true, false, true, false);
        assertThat(overrideShadowTools).containsExactly(
                "escalate_to_owner", "noop", "read_chat", "recall_memory", "save_shadow_draft", "search_chat_history");

        ResolvedPolicy shadow = resolver.resolve(102L, List.of("friend", "shadow"));
        List<String> shadowTools = shaper.shapeTools(shadow, true, true, false, true, false);
        assertThat(shadowTools).containsExactly(
                "escalate_to_owner", "noop", "read_chat", "recall_memory", "save_shadow_draft", "search_chat_history");
    }

    @Test
    void omitsWriteAndShadowToolsInObserveOnlyAndIgnoreModes() {
        PolicyCatalog base = loader.load(Path.of("config/policies.yaml"));
        PolicyCatalog withObserve = PolicyFixtures.withChatOverride(
                base,
                200L,
                PolicyFixtures.policyPatchBuilder().mode(PolicyMode.OBSERVE_ONLY).build());
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(withObserve);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(withObserve);

        ResolvedPolicy observeOnly = resolver.resolve(200L, List.of("friend"));
        assertThat(shaper.shapeTools(observeOnly, true, true, false, true, false))
                .containsExactly("read_chat", "recall_memory", "search_chat_history");

        ResolvedPolicy untagged = resolver.resolve(201L, List.of());
        assertThat(shaper.shapeTools(untagged, true, true, false, true, false)).isEmpty();
    }

    @Test
    void gatesRecallMemoryOnHonchoSyncAndExposesOptionalClientDocAndSearchTools() {
        PolicyCatalog catalog = loader.load(Path.of("config/policies.yaml"));
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalog);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(catalog);

        ResolvedPolicy noHonchoFriend = resolver.resolve(103L, List.of("friend", "no_honcho"));
        assertThat(shaper.shapeTools(noHonchoFriend, true, true, false, true, false))
                .doesNotContain("recall_memory")
                .contains("read_chat", "search_chat_history", "send_message");

        ResolvedPolicy client = resolver.resolve(104L, List.of("client"));
        assertThat(shaper.shapeTools(client, true, true, false, true, false))
                .contains("list_jailed_docs", "read_jailed_doc", "web_search", "recall_memory")
                .isSorted();
    }

    @Test
    void stripsUnconfiguredJailedDocsAndDisabledWebSearchWhileStayingSorted() {
        PolicyCatalog catalog = loader.load(Path.of("config/policies.yaml"));
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalog);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(catalog);

        ResolvedPolicy colleague = resolver.resolve(110L, List.of("colleague"));
        ResolvedPolicy client = resolver.resolve(111L, List.of("client"));

        assertThat(shaper.shapeTools(colleague, false, false, false, true, false))
                .doesNotContain("list_jailed_docs", "read_jailed_doc", "web_search")
                .contains("read_chat", "recall_memory", "send_message")
                .isSorted();

        assertThat(shaper.shapeTools(client, false, false, false, true, false))
                .doesNotContain("list_jailed_docs", "read_jailed_doc", "web_search")
                .contains("read_chat", "recall_memory", "send_message")
                .isSorted();

        assertThat(shaper.shapeTools(client, true, false, false, true, false))
                .contains("list_jailed_docs", "read_jailed_doc")
                .doesNotContain("web_search")
                .isSorted();

        assertThat(shaper.shapeTools(client, false, true, false, true, false))
                .contains("web_search")
                .doesNotContain("list_jailed_docs", "read_jailed_doc")
                .isSorted();
    }

    @Test
    void neverExposesRunnerInternalToolsEvenIfMisconfiguredInToolpack() {
        PolicyCatalog base = loader.load(Path.of("config/policies.yaml"));
        Map<String, List<String>> misconfiguredToolpacks = new LinkedHashMap<>(base.toolpacks());
        misconfiguredToolpacks.put(
                "personal",
                List.of("read_chat", "get_job_status", "get_message_media", "leave_chat", "cancel_outbound_jobs", "send_message"));

        PolicyCatalog misconfigured = new PolicyCatalog(
                base.defaults(),
                misconfiguredToolpacks,
                base.primaryProfiles(),
                base.modifiers(),
                base.chatOverrides());
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(misconfigured);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(misconfigured);

        ResolvedPolicy friend = resolver.resolve(105L, List.of("friend"));
        assertThat(shaper.shapeTools(friend, true, true, false, true, false))
                .containsExactly("escalate_to_owner", "noop", "read_chat", "send_message");
        ResolvedPolicy shadowFriend = resolver.resolve(105L, List.of("friend", "shadow"));
        assertThat(shaper.shapeTools(shadowFriend, true, true, false, true, false))
                .containsExactly("escalate_to_owner", "noop", "read_chat", "save_shadow_draft");
    }

    @Test
    void shapesToEmptyWhenToolpacksAndProfileToolpackAreOmitted() {
        String yaml = PolicyFixtures.baselineDefaultsYaml() + """
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    model: none
                    reasoning_effort: none
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    cold_start_voice_notes: []
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  friend:
                    priority: 20
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    model: kimi-k3.1-pro
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    cold_start_voice_notes: []
                    pickup_curve: { min_delay: 30s, max_delay: 5m, urgency_multiplier: 0.5 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: process, max_size_bytes: 1000, exceed_action: ignore }
                      voice: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      audio: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      video_note: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      video: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 10, max_size_bytes: 1000, exceed_action: ignore }
                      sticker: { static_action: process, animated_action: process, max_size_bytes: 1000, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  shadow:
                    priority: 10
                    mode: shadow_draft
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    model: claude-sonnet-4-5
                    reasoning_effort: low
                    cache_ttl: 1h
                    session_idle_ttl: 1h
                    cold_start_voice_notes: []
                    pickup_curve: { min_delay: 1m, max_delay: 5m, urgency_multiplier: 0.5 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: process, max_size_bytes: 1000, exceed_action: ignore }
                      voice: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      audio: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      video_note: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      video: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 10, max_size_bytes: 1000, exceed_action: ignore }
                      sticker: { static_action: process, animated_action: process, max_size_bytes: 1000, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                """;
        PolicyCatalog catalog = loader.loadYaml(yaml);
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalog);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(catalog);

        assertThat(catalog.toolpacks()).isEmpty();
        assertThat(shaper.shapeTools(resolver.resolve(301L, List.of("friend")), true, true, false, true, false)).isEmpty();
        assertThat(shaper.shapeTools(resolver.resolve(302L, List.of("shadow")), true, true, false, true, false)).isEmpty();
    }

    @Test
    void exposesRecordDirectiveOutcomeOnlyWhenActiveDirectivesPresentInActionableModes() {
        PolicyCatalog catalog = loader.load(Path.of("config/policies.yaml"));
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalog);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(catalog);

        ResolvedPolicy friend = resolver.resolve(401L, List.of("friend"));
        assertThat(shaper.shapeTools(friend, false, false, false, true, false))
                .doesNotContain("record_directive_outcome");
        assertThat(shaper.shapeTools(friend, false, false, true, true, false))
                .contains("record_directive_outcome")
                .isSorted();

        ResolvedPolicy shadow = resolver.resolve(402L, List.of("friend", "shadow"));
        assertThat(shaper.shapeTools(shadow, false, false, true, true, false))
                .contains("record_directive_outcome", "save_shadow_draft")
                .isSorted();

        ResolvedPolicy untagged = resolver.resolve(403L, List.of());
        assertThat(shaper.shapeTools(untagged, false, false, true, true, false)).isEmpty();
    }

    @Test
    void reflectsHotReloadedToolpackChangesFromPolicyCatalogProvider() {
        PolicyCatalog base = loader.load(Path.of("config/policies.yaml"));
        java.util.concurrent.atomic.AtomicReference<PolicyCatalog> ref =
                new java.util.concurrent.atomic.AtomicReference<>(base);
        PolicyCatalogProvider provider = new PolicyCatalogProvider() {
            @Override
            public PolicyCatalog current() {
                return ref.get();
            }

            @Override
            public ReloadResult reload() {
                return ReloadResult.success(false, ref.get(), java.time.Instant.now());
            }
        };

        PolicyResolver resolver = new PolicyResolver(provider);
        ToolpackShaper shaper = new ToolpackShaper(provider);
        ResolvedPolicy friend = resolver.resolve(101L, List.of("friend"));
        assertThat(shaper.shapeTools(friend, true, true, false, true, false)).doesNotContain("web_search");

        Map<String, List<String>> updatedToolpacks = new LinkedHashMap<>(base.toolpacks());
        updatedToolpacks.put("personal", List.of("read_chat", "web_search", "send_message"));
        ref.set(new PolicyCatalog(
                base.defaults(),
                updatedToolpacks,
                base.primaryProfiles(),
                base.modifiers(),
                base.chatOverrides()));

        assertThat(shaper.shapeTools(friend, true, true, false, true, false)).contains("web_search").isSorted();
    }

    @Test
    void stripsRecallMemoryWhenMemoryBackendUnavailableEvenIfHonchoSyncTrue() {
        PolicyCatalog catalog = loader.load(Path.of("config/policies.yaml"));
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalog);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(catalog);

        ResolvedPolicy friend = resolver.resolve(501L, List.of("friend"));
        assertThat(friend.honchoSync()).isTrue();
        assertThat(shaper.shapeTools(friend, false, false, false, false, false))
                .doesNotContain("recall_memory")
                .contains("read_chat", "search_chat_history", "send_message")
                .isSorted();
        assertThat(shaper.shapeTools(friend, false, false, false, true, false))
                .contains("recall_memory")
                .isSorted();

        ResolvedPolicy noHonchoFriend = resolver.resolve(502L, List.of("friend", "no_honcho"));
        assertThat(noHonchoFriend.honchoSync()).isFalse();
        assertThat(shaper.shapeTools(noHonchoFriend, false, false, false, true, false))
                .doesNotContain("recall_memory")
                .isSorted();

        ResolvedPolicy shadow = resolver.resolve(503L, List.of("friend", "shadow"));
        assertThat(shadow.honchoSync()).isTrue();
        assertThat(shaper.shapeTools(shadow, false, false, false, false, false))
                .doesNotContain("recall_memory")
                .contains("save_shadow_draft")
                .isSorted();

        assertThat(ContactMemoryProvider.noop().isAvailable()).isFalse();
        ContactMemoryProvider customDefault = new ContactMemoryProvider() {
            @Override
            public Optional<com.impatient0.envoy.runner.ContactMemorySnapshot> loadOnWake(
                    long chatId, String externalPeerId, ResolvedPolicy policy) {
                return Optional.empty();
            }

            @Override
            public String recallMemory(
                    long chatId,
                    String externalPeerId,
                    ResolvedPolicy policy,
                    String question,
                    com.impatient0.envoy.runner.MemoryRecallSubject subject) {
                return "";
            }
        };
        assertThat(customDefault.isAvailable()).isTrue();
    }

    @Test
    void gatesSendStickerOnGroundedStickerCatalogAndAutonomousMode() {
        PolicyCatalog catalog = loader.load(Path.of("config/policies.yaml"));
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalog);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(catalog);

        assertThat(ToolpackShaper.DIALOG_WRITE_TOOLS).contains("send_sticker");

        ResolvedPolicy friend = resolver.resolve(601L, List.of("friend"));
        assertThat(shaper.shapeTools(friend, false, false, false, true, false))
                .doesNotContain("send_sticker");
        assertThat(shaper.shapeTools(friend, false, false, false, true, true))
                .contains("send_sticker")
                .isSorted();

        // Colleague and client toolpacks keep send_sticker opt-in even with a grounded catalog.
        ResolvedPolicy colleague = resolver.resolve(602L, List.of("colleague"));
        assertThat(shaper.shapeTools(colleague, true, false, false, true, true))
                .doesNotContain("send_sticker");
        ResolvedPolicy client = resolver.resolve(603L, List.of("client"));
        assertThat(shaper.shapeTools(client, true, true, false, true, true))
                .doesNotContain("send_sticker");

        // Non-autonomous modes always strip send_sticker even when hasGroundedStickerCatalog == true.
        ResolvedPolicy shadowFriend = resolver.resolve(604L, List.of("friend", "shadow"));
        assertThat(shadowFriend.mode()).isEqualTo(PolicyMode.SHADOW_DRAFT);
        assertThat(shaper.shapeTools(shadowFriend, false, false, false, true, true))
                .doesNotContain("send_sticker")
                .contains("save_shadow_draft");

        PolicyCatalog withObserveOverride = PolicyFixtures.withChatOverride(
                catalog,
                605L,
                PolicyFixtures.policyPatchBuilder().mode(PolicyMode.OBSERVE_ONLY).build());
        ResolvedPolicy observeFriend = PolicyResolver.forStaticCatalog(withObserveOverride).resolve(605L, List.of("friend"));
        assertThat(observeFriend.mode()).isEqualTo(PolicyMode.OBSERVE_ONLY);
        assertThat(ToolpackShaper.forStaticCatalog(withObserveOverride).shapeTools(observeFriend, false, false, false, true, true))
                .doesNotContain("send_sticker");
    }

    @Test
    void shapesTailWatchToolsAsStrictlyReadOnlyPlusEscalateAndNoop() {
        PolicyCatalog base = loader.load(Path.of("config/policies.yaml"));
        PolicyCatalog withObserveOverride = PolicyFixtures.withChatOverride(
                base,
                701L,
                PolicyFixtures.policyPatchBuilder().mode(PolicyMode.OBSERVE_ONLY).build());
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(withObserveOverride);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(withObserveOverride);

        ResolvedPolicy observeClient = resolver.resolve(701L, List.of("client"));
        assertThat(observeClient.mode()).isEqualTo(PolicyMode.OBSERVE_ONLY);

        List<String> tailWatchAllAvailable = shaper.shapeTailWatchTools(observeClient, true, true, true);
        assertThat(tailWatchAllAvailable)
                .isSorted()
                .contains("read_chat", "search_chat_history", "recall_memory", "list_jailed_docs", "read_jailed_doc", "web_search", "escalate_to_owner", "noop")
                .doesNotContainAnyElementsOf(ToolpackShaper.DIALOG_WRITE_TOOLS)
                .doesNotContain(
                        ToolpackShaper.SHADOW_DRAFT_TOOL,
                        ToolpackShaper.RECORD_DIRECTIVE_OUTCOME_TOOL)
                .doesNotContainAnyElementsOf(ToolpackShaper.FORBIDDEN_LLM_TOOLS);

        List<String> tailWatchMinimal = shaper.shapeTailWatchTools(observeClient, false, false, false);
        assertThat(tailWatchMinimal)
                .isSorted()
                .contains("read_chat", "search_chat_history", "escalate_to_owner", "noop")
                .doesNotContain("recall_memory", "list_jailed_docs", "read_jailed_doc", "web_search", "save_shadow_draft", "record_directive_outcome")
                .doesNotContainAnyElementsOf(ToolpackShaper.DIALOG_WRITE_TOOLS);

        // Rejects non-OBSERVE_ONLY modes fail-closed.
        ResolvedPolicy autonomousFriend = resolver.resolve(702L, List.of("friend"));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> shaper.shapeTailWatchTools(autonomousFriend, false, false, true))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
