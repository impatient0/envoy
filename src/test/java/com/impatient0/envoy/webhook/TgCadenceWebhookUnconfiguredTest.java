package com.impatient0.envoy.webhook;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.impatient0.envoy.runner.DialogActorCoordinator;
import java.nio.charset.StandardCharsets;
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
            return new DialogActorCoordinator(context -> {});
        }

        @Bean
        IncomingBurstDispatcher incomingBurstDispatcher(DialogActorCoordinator coordinator) {
            return coordinator::submit;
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
