package com.impatient0.envoy.honcho;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.ContactMemorySnapshot;
import com.impatient0.envoy.runner.MemoryRecallSubject;
import com.impatient0.envoy.testsupport.HonchoFixtures;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.json.JsonMapper;

class HonchoContactMemoryProviderTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private PolicyResolver policyResolver;
    private HonchoScopeFirewall scopeFirewall;
    private HonchoContactMemoryProvider provider;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        policyResolver = PolicyResolver.forStaticCatalog(catalog);

        HonchoProperties props = new HonchoProperties();
        props.setBaseUrl(wireMock.baseUrl());
        props.setWorkspaceId("envoy");
        props.setOwnerPeerId("owner");
        props.setMaxConclusions(25);
        props.setChatReasoningLevel("low");

        HonchoPeerIdResolver idResolver = new HonchoPeerIdResolver();
        scopeFirewall = new HonchoScopeFirewall(idResolver);
        HttpHonchoClient client = HonchoFixtures.httpHonchoClient(
                HttpClient.newHttpClient(), JSON_MAPPER, wireMock.baseUrl(), null, Duration.ofSeconds(5));
        provider = new HonchoContactMemoryProvider(client, props, idResolver, scopeFirewall);
    }

    @Test
    void isAvailableReturnsTrueWhenConfigured() {
        assertThat(provider.isAvailable()).isTrue();
    }

    @Test
    void scopeFirewallDeduplicatesTrimsAndNeverPrependsChatSessionId() {
        assertThat(scopeFirewall.resolveChatSessionId(303L)).isEqualTo("tg_dm_303");

        ResolvedPolicy base = policyResolver.resolve(303L, List.of("client"));
        ResolvedPolicy messy = PolicyFixtures.resolvedPolicyBuilder(base)
                .allowedHonchoScopes(Arrays.asList("  work  ", "", "   ", "personal_shareable", "work"))
                .build();
        assertThat(scopeFirewall.resolveAllowedSharedScopes(messy))
                .containsExactly("work", "personal_shareable");

        ResolvedPolicy blankOnly = PolicyFixtures.resolvedPolicyBuilder(base)
                .allowedHonchoScopes(Arrays.asList("  ", ""))
                .build();
        assertThat(scopeFirewall.resolveAllowedSharedScopes(blankOnly)).isEmpty();
    }

    @Test
    void disablesAllHonchoHttpCallsWhenPolicyHonchoSyncIsFalse() {
        ResolvedPolicy untagged = policyResolver.resolve(101L, List.of());
        ResolvedPolicy noHonchoFriend = policyResolver.resolve(101L, List.of("friend", "no_honcho"));

        assertThat(provider.loadOnWake(101L, null, untagged)).isEmpty();
        assertThat(provider.recallMemory(101L, null, untagged, "Any plans?", MemoryRecallSubject.CONTACT))
                .contains("disabled");
        assertThat(provider.recallMemory(101L, null, untagged, "Any promises?", MemoryRecallSubject.OWNER))
                .contains("disabled");
        assertThat(provider.recallMemory(101L, null, untagged, "Any travel?", MemoryRecallSubject.SHARED))
                .contains("disabled");

        assertThat(provider.loadOnWake(101L, "alice_ext", noHonchoFriend)).isEmpty();
        assertThat(provider.recallMemory(101L, "alice_ext", noHonchoFriend, "Any plans?", MemoryRecallSubject.CONTACT))
                .contains("disabled");

        assertThat(wireMock.getAllServeEvents()).isEmpty();
    }

    @Test
    void skipsLoadOnWakeWithZeroHttpCallsForIgnoreAndObserveOnlyModes() {
        ResolvedPolicy base = policyResolver.resolve(102L, List.of("friend"));
        ResolvedPolicy observeOnly = PolicyFixtures.resolvedPolicyBuilder(base)
                .mode(PolicyMode.OBSERVE_ONLY)
                .build();
        ResolvedPolicy ignore = PolicyFixtures.resolvedPolicyBuilder(base)
                .mode(PolicyMode.IGNORE)
                .build();

        assertThat(provider.loadOnWake(102L, "bob", observeOnly)).isEmpty();
        assertThat(provider.loadOnWake(102L, "bob", ignore)).isEmpty();
        assertThat(wireMock.getAllServeEvents()).isEmpty();
    }

    @Test
    void failsClosedWithZeroHttpCallsWhenContactAliasesOwnerPeer() {
        ResolvedPolicy friend = policyResolver.resolve(103L, List.of("friend"));

        assertThat(provider.loadOnWake(103L, "owner", friend)).isEmpty();
        assertThat(provider.recallMemory(103L, "owner", friend, "Secret?", MemoryRecallSubject.CONTACT))
                .contains("aliases the owner peer");
        assertThat(provider.recallMemory(103L, "owner", friend, "Secret?", MemoryRecallSubject.OWNER))
                .contains("aliases the owner peer");
        assertThat(provider.recallMemory(103L, "owner", friend, "Secret?", MemoryRecallSubject.SHARED))
                .contains("aliases the owner peer");

        assertThat(wireMock.getAllServeEvents()).isEmpty();
    }

    @Test
    void emptyAllowedScopesUsesChatSessionOnlyAndMakesZeroOwnerPeerCalls() {
        PolicyCatalog base = policyResolver.catalogProvider().current();
        PolicyCatalog emptyScopesCatalog = PolicyFixtures.withChatOverride(
                base,
                202L,
                PolicyFixtures.policyPatchBuilder().allowedHonchoScopes(List.of()).build());
        ResolvedPolicy shadow = PolicyResolver.forStaticCatalog(emptyScopesCatalog)
                .resolve(202L, List.of("friend", "shadow"));
        assertThat(shadow.honchoSync()).isTrue();
        assertThat(shadow.allowedHonchoScopes()).isEmpty();

        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_202/card"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"peer_card":["Product designer","Based in Lisbon"]}
                        """)));
        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_202/card?target=owner"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"peer_card":["Met at Lisbon conference"]}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_202/representation"))
                .withRequestBody(matchingJsonPath("$.session_id", equalTo("tg_dm_202")))
                .withRequestBody(matchingJsonPath("$[?(!@.scope)]"))
                .withRequestBody(matchingJsonPath("$[?(!@.target)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"representation":"Collaborating on onboarding redesign."}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_202/chat"))
                .withRequestBody(matchingJsonPath("$.session_id", equalTo("tg_dm_202")))
                .withRequestBody(matchingJsonPath("$[?(!@.scope)]"))
                .withRequestBody(matchingJsonPath("$[?(!@.target)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"content":"Discussed onboarding mocks last week."}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_202/chat"))
                .withRequestBody(matchingJsonPath("$.session_id", equalTo("tg_dm_202")))
                .withRequestBody(matchingJsonPath("$[?(!@.scope)]"))
                .withRequestBody(matchingJsonPath("$.target", equalTo("owner")))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"content":"Promised to send slides Friday."}
                        """)));

        Optional<ContactMemorySnapshot> snapshot = provider.loadOnWake(202L, null, shadow);
        assertThat(snapshot).isPresent();
        assertThat(snapshot.get().peerCard()).isEqualTo("- Product designer\n- Based in Lisbon");
        assertThat(snapshot.get().representation()).isEqualTo("Collaborating on onboarding redesign.");
        assertThat(snapshot.get().ownerCardInChat()).isEqualTo("- Met at Lisbon conference");
        assertThat(snapshot.get().sharedOwnerRepresentation()).isNull();

        assertThat(provider.recallMemory(202L, null, shadow, "What did we discuss last week?", null))
                .isEqualTo("Discussed onboarding mocks last week.");
        assertThat(provider.recallMemory(
                        202L, null, shadow, "What did I promise?", MemoryRecallSubject.OWNER))
                .isEqualTo("Promised to send slides Friday.");
        assertThat(provider.recallMemory(
                        202L, null, shadow, "Any shared travel plans?", MemoryRecallSubject.SHARED))
                .isEqualTo("Shared owner memory scopes are not permitted for this contact policy.");

        wireMock.verify(0, postRequestedFor(urlPathMatching("/v3/workspaces/envoy/peers/owner/.*")));
        wireMock.verify(0, getRequestedFor(urlPathMatching("/v3/workspaces/envoy/peers/owner/.*")));
        wireMock.verify(1, getRequestedFor(urlEqualTo("/v3/workspaces/envoy/peers/tg_202/card?target=owner")));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/v3/workspaces/envoy/peers/tg_202/representation")));
    }

    @Test
    void nonEmptyAllowedScopesQueriesOwnerSeparatelyFromContactSession() {
        ResolvedPolicy clientPolicy = policyResolver.resolve(303L, List.of("client"));
        assertThat(clientPolicy.allowedHonchoScopes()).containsExactly("work");

        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/acme_ceo/card"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"peer_card":["CTO at Acme"]}
                        """)));
        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/acme_ceo/card?target=owner"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"peer_card":["Leads platform engineering"]}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/acme_ceo/representation"))
                .withRequestBody(matchingJsonPath("$.session_id", equalTo("tg_dm_303")))
                .withRequestBody(matchingJsonPath("$[?(!@.scope)]"))
                .withRequestBody(matchingJsonPath("$[?(!@.target)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"representation":"Waiting on Q4 proposal."}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/owner/representation"))
                .withRequestBody(matchingJsonPath("$.scope.length()", equalTo("1")))
                .withRequestBody(matchingJsonPath("$.scope[0]", equalTo("work")))
                .withRequestBody(matchingJsonPath("$[?(!@.session_id)]"))
                .withRequestBody(matchingJsonPath("$[?(!@.target)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"representation":"Office hours Tue-Thu."}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/acme_ceo/chat"))
                .withRequestBody(matchingJsonPath("$.session_id", equalTo("tg_dm_303")))
                .withRequestBody(matchingJsonPath("$[?(!@.scope)]"))
                .withRequestBody(matchingJsonPath("$[?(!@.target)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"content":"Deadline is next Tuesday."}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/acme_ceo/chat"))
                .withRequestBody(matchingJsonPath("$.session_id", equalTo("tg_dm_303")))
                .withRequestBody(matchingJsonPath("$[?(!@.scope)]"))
                .withRequestBody(matchingJsonPath("$.target", equalTo("owner")))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"content":"Owner offered a revised quote."}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/owner/chat"))
                .withRequestBody(matchingJsonPath("$.scope.length()", equalTo("1")))
                .withRequestBody(matchingJsonPath("$.scope[0]", equalTo("work")))
                .withRequestBody(matchingJsonPath("$[?(!@.session_id)]"))
                .withRequestBody(matchingJsonPath("$[?(!@.target)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"content":"Owner is out Friday."}
                        """)));

        Optional<ContactMemorySnapshot> snapshot = provider.loadOnWake(303L, "acme_ceo", clientPolicy);
        assertThat(snapshot).isPresent();
        assertThat(snapshot.get().peerCard()).isEqualTo("- CTO at Acme");
        assertThat(snapshot.get().representation()).isEqualTo("Waiting on Q4 proposal.");
        assertThat(snapshot.get().ownerCardInChat()).isEqualTo("- Leads platform engineering");
        assertThat(snapshot.get().sharedOwnerRepresentation()).isEqualTo("Office hours Tue-Thu.");

        assertThat(provider.recallMemory(
                        303L, "acme_ceo", clientPolicy, "What is the proposal deadline?", MemoryRecallSubject.CONTACT))
                .isEqualTo("Deadline is next Tuesday.");
        assertThat(provider.recallMemory(
                        303L, "acme_ceo", clientPolicy, "What did the owner offer?", MemoryRecallSubject.OWNER))
                .isEqualTo("Owner offered a revised quote.");
        assertThat(provider.recallMemory(
                        303L, "acme_ceo", clientPolicy, "Is owner available Friday?", MemoryRecallSubject.SHARED))
                .isEqualTo("Owner is out Friday.");

        wireMock.verify(postRequestedFor(urlEqualTo("/v3/workspaces/envoy/peers/acme_ceo/representation"))
                .withRequestBody(matchingJsonPath("$.max_conclusions", equalTo("25"))));
        wireMock.verify(postRequestedFor(urlEqualTo("/v3/workspaces/envoy/peers/owner/representation"))
                .withRequestBody(matchingJsonPath("$.max_conclusions", equalTo("25"))));
        wireMock.verify(postRequestedFor(urlEqualTo("/v3/workspaces/envoy/peers/owner/chat"))
                .withRequestBody(matchingJsonPath("$.reasoning_level", equalTo("low")))
                .withRequestBody(matchingJsonPath("$.stream", equalTo("false"))));
    }

    @Test
    void loadOnWakeSurvivesPartialNotFoundWithoutDroppingOtherFields() {
        ResolvedPolicy friend = policyResolver.resolve(405L, List.of("friend"));

        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_405/card"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"peer_card":["Runner"]}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_405/representation"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"representation":"Training for a marathon."}
                        """)));
        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_405/card?target=owner"))
                .willReturn(aResponse().withStatus(404)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/owner/representation"))
                .willReturn(aResponse().withStatus(404)));

        Optional<ContactMemorySnapshot> snapshot = provider.loadOnWake(405L, null, friend);
        assertThat(snapshot).isPresent();
        assertThat(snapshot.get().peerCard()).isEqualTo("- Runner");
        assertThat(snapshot.get().representation()).isEqualTo("Training for a marathon.");
        assertThat(snapshot.get().ownerCardInChat()).isNull();
        assertThat(snapshot.get().sharedOwnerRepresentation()).isNull();
    }

    @Test
    void loadOnWakeFailsOpenOnNotFoundAndTransientHonchoErrorsAndHandlesRecallNotFound() {
        ResolvedPolicy friend = policyResolver.resolve(404L, List.of("friend"));

        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_404/card"))
                .willReturn(aResponse().withStatus(404)));
        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_404/card?target=owner"))
                .willReturn(aResponse().withStatus(404)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_404/representation"))
                .willReturn(aResponse().withStatus(500).withBody("internal error")));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/owner/representation"))
                .willReturn(aResponse().withStatus(404)));

        assertThat(provider.loadOnWake(404L, null, friend)).isEmpty();

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_404/chat"))
                .willReturn(aResponse().withStatus(404)));
        assertThat(provider.recallMemory(404L, null, friend, "Where did we meet?", MemoryRecallSubject.CONTACT))
                .isEqualTo("No long-term memory is indexed for this contact yet.");
        assertThat(provider.recallMemory(404L, null, friend, "What did I say?", MemoryRecallSubject.OWNER))
                .isEqualTo("No long-term memory is indexed for this contact yet.");

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/owner/chat"))
                .willReturn(aResponse().withStatus(404)));
        assertThat(provider.recallMemory(404L, null, friend, "Shared plans?", MemoryRecallSubject.SHARED))
                .isEqualTo("No shared owner memory is available in the permitted scopes yet.");

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_404/chat"))
                .willReturn(aResponse().withStatus(503).withBody("unavailable")));
        assertThat(provider.recallMemory(404L, null, friend, "Where did we meet?", MemoryRecallSubject.CONTACT))
                .contains("temporarily unavailable");
    }
}
