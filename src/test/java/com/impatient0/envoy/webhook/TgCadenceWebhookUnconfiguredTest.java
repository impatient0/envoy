package com.impatient0.envoy.webhook;

import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(TgCadenceWebhookController.class)
@Import({WebhookConfiguration.class, TgCadenceWebhookUnconfiguredTest.SliceSupportConfig.class})
@TestPropertySource(properties = {
        "envoy.webhook.secret="
})
class TgCadenceWebhookUnconfiguredTest {

    @TestConfiguration
    static class SliceSupportConfig {
        @Bean
        DialogActorCoordinator dialogActorCoordinator() {
            return RunnerFixtures.dialogActorCoordinator(context -> {});
        }

        @Bean
        IncomingBurstDispatcher incomingBurstDispatcher(DialogActorCoordinator coordinator) {
            return coordinator::submit;
        }

        @Bean
        PolicyCatalogProvider policyCatalogProvider() {
            return PolicyCatalogProvider.staticCatalog(
                    new PolicyLoader().load(Path.of("config/policies.yaml")));
        }

        @Bean
        ContactSettingsService contactSettingsService() {
            return StateWebhookFixtures.permissiveContactSettingsService();
        }

        @Bean
        EffectiveModeResolver effectiveModeResolver(Clock clock) {
            return new EffectiveModeResolver(mock(DirectiveRepository.class), clock, Duration.ofMinutes(30));
        }

        @Bean
        LiveMonitorEventBus liveMonitorEventBus() {
            return new LiveMonitorEventBus();
        }

        @Bean
        ComposingHoldRegistry composingHoldRegistry(Clock clock, LiveMonitorEventBus bus) {
            return StateWebhookFixtures.composingHoldRegistry(Duration.ofSeconds(30), clock, bus);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Test
    void returns503WhenWebhookSecretIsBlank() throws Exception {
        mockMvc.perform(post("/webhooks/tg-cadence")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(WebhookSignatureVerifier.TIMESTAMP_HEADER, "1732560000")
                        .header(WebhookSignatureVerifier.SIGNATURE_V2_HEADER, "a".repeat(64))
                        .content("{}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("webhook_not_configured"));
    }
}
