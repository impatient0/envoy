package com.impatient0.envoy.honcho;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.ContactMemorySnapshot;
import com.impatient0.envoy.testsupport.HonchoFixtures;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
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
    private HonchoContactMemoryProvider provider;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        policyResolver = new PolicyResolver(catalog);

        HonchoProperties props = new HonchoProperties();
        props.setBaseUrl(wireMock.baseUrl());
        props.setWorkspaceId("envoy");
        props.setMaxConclusions(25);
        props.setChatReasoningLevel("low");

        HonchoPeerIdResolver idResolver = new HonchoPeerIdResolver();
        HonchoScopeFirewall scopeFirewall = new HonchoScopeFirewall(idResolver);
        HttpHonchoClient client = HonchoFixtures.httpHonchoClient(
                HttpClient.newHttpClient(), JSON_MAPPER, wireMock.baseUrl(), null, Duration.ofSeconds(5));
        provider = new HonchoContactMemoryProvider(client, props, idResolver, scopeFirewall);
    }

    @Test
    void isAvailableReturnsTrueWhenConfigured() {
        assertThat(provider.isAvailable()).isTrue();
    }

    @Test
    void disablesAllHonchoHttpCallsWhenPolicyHonchoSyncIsFalse() {
        ResolvedPolicy untagged = policyResolver.resolve(101L, List.of());
        ResolvedPolicy noHonchoFriend = policyResolver.resolve(101L, List.of("friend", "no_honcho"));

        assertThat(provider.loadOnWake(101L, null, untagged)).isEmpty();
        assertThat(provider.recallMemory(101L, null, untagged, "Any plans?")).contains("disabled");

        assertThat(provider.loadOnWake(101L, "alice_ext", noHonchoFriend)).isEmpty();
        assertThat(provider.recallMemory(101L, "alice_ext", noHonchoFriend, "Any plans?")).contains("disabled");

        assertThat(wireMock.getAllServeEvents()).isEmpty();
    }

    @Test
    void emptyAllowedScopesUsesSessionIdOnlyAndFormatsPeerCardList() {
        PolicyCatalog base = policyResolver.catalogProvider().current();
        PolicyCatalog emptyScopesCatalog = new PolicyCatalog(
                base.defaults(),
                base.toolpacks(),
                base.primaryProfiles(),
                base.modifiers(),
                java.util.Map.of(
                        202L,
                        new PolicyCatalog.PolicyPatch(
                                null, null, List.of(), null, null, null, null, null, null, null, null, null)));
        ResolvedPolicy shadow = new PolicyResolver(emptyScopesCatalog).resolve(202L, List.of("friend", "shadow"));
        assertThat(shadow.honchoSync()).isTrue();
        assertThat(shadow.allowedHonchoScopes()).isEmpty();

        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_202/card"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"peer_card":["Product designer","Based in Lisbon"]}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_202/representation"))
                .withRequestBody(matchingJsonPath("$.session_id", equalTo("tg_dm_202")))
                .withRequestBody(matchingJsonPath("$[?(!@.scope)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"representation":"Collaborating on onboarding redesign."}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_202/chat"))
                .withRequestBody(matchingJsonPath("$.session_id", equalTo("tg_dm_202")))
                .withRequestBody(matchingJsonPath("$[?(!@.scope)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"content":"Discussed onboarding mocks last week."}
                        """)));

        Optional<ContactMemorySnapshot> snapshot = provider.loadOnWake(202L, null, shadow);
        assertThat(snapshot).isPresent();
        assertThat(snapshot.get().peerCard()).isEqualTo("- Product designer\n- Based in Lisbon");
        assertThat(snapshot.get().representation()).isEqualTo("Collaborating on onboarding redesign.");

        String answer = provider.recallMemory(202L, null, shadow, "What did we discuss last week?");
        assertThat(answer).isEqualTo("Discussed onboarding mocks last week.");
    }

    @Test
    void nonEmptyAllowedScopesUsesScopedUnionAndOmitsSessionId() {
        ResolvedPolicy clientPolicy = policyResolver.resolve(303L, List.of("client"));
        assertThat(clientPolicy.allowedHonchoScopes()).containsExactly("work");

        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/acme_ceo/card"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"peer_card":["CTO at Acme"]}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/acme_ceo/representation"))
                .withRequestBody(matchingJsonPath("$.scope[0]", equalTo("tg_dm_303")))
                .withRequestBody(matchingJsonPath("$.scope[1]", equalTo("work")))
                .withRequestBody(matchingJsonPath("$[?(!@.session_id)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"representation":"Waiting on Q4 proposal."}
                        """)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/acme_ceo/chat"))
                .withRequestBody(matchingJsonPath("$.scope[0]", equalTo("tg_dm_303")))
                .withRequestBody(matchingJsonPath("$.scope[1]", equalTo("work")))
                .withRequestBody(matchingJsonPath("$[?(!@.session_id)]"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"content":"Deadline is next Tuesday."}
                        """)));

        Optional<ContactMemorySnapshot> snapshot = provider.loadOnWake(303L, "acme_ceo", clientPolicy);
        assertThat(snapshot).isPresent();
        assertThat(snapshot.get().peerCard()).isEqualTo("- CTO at Acme");

        String recall = provider.recallMemory(303L, "acme_ceo", clientPolicy, "What is the proposal deadline?");
        assertThat(recall).isEqualTo("Deadline is next Tuesday.");

        wireMock.verify(postRequestedFor(urlEqualTo("/v3/workspaces/envoy/peers/acme_ceo/representation"))
                .withRequestBody(matchingJsonPath("$.max_conclusions", equalTo("25"))));
        wireMock.verify(postRequestedFor(urlEqualTo("/v3/workspaces/envoy/peers/acme_ceo/chat"))
                .withRequestBody(matchingJsonPath("$.reasoning_level", equalTo("low")))
                .withRequestBody(matchingJsonPath("$.stream", equalTo("false"))));
    }

    @Test
    void loadOnWakeFailsOpenOnNotFoundAndTransientHonchoErrors() {
        ResolvedPolicy friend = policyResolver.resolve(404L, List.of("friend"));

        wireMock.stubFor(get(urlEqualTo("/v3/workspaces/envoy/peers/tg_404/card"))
                .willReturn(aResponse().withStatus(404)));
        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_404/representation"))
                .willReturn(aResponse().withStatus(500).withBody("internal error")));

        assertThat(provider.loadOnWake(404L, null, friend)).isEmpty();

        wireMock.stubFor(post(urlEqualTo("/v3/workspaces/envoy/peers/tg_404/chat"))
                .willReturn(aResponse().withStatus(503).withBody("unavailable")));
        assertThat(provider.recallMemory(404L, null, friend, "Where did we meet?"))
                .contains("temporarily unavailable");
    }
}
