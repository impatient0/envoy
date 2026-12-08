package com.impatient0.envoy.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.runner.DialogTurnRunner;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.runner.TurnHandler;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;

// Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
// WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LlmConfigurationSpringTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("llm-config-test.db"));
        registry.add("envoy.llm.model-routes.text-only-model.provider", () -> "openrouter");
        registry.add("envoy.llm.model-routes.text-only-model.supports-vision", () -> "false");
    }

    @Autowired
    LlmProperties llmProperties;

    @Autowired
    LlmRouter llmRouter;

    @Autowired
    RunnerProperties runnerProperties;

    @Autowired
    TurnHandler turnHandler;

    @Test
    void bindsAllFiveProvidersDefaultOpenRouterAndKimiOpenRouterPinning() {
        assertThat(llmProperties.getDefaultProvider()).isEqualTo("openrouter");
        assertThat(llmProperties.getProviders())
                .containsKeys("openrouter", "anthropic", "google", "moonshot", "aitunnel");
        assertThat(llmProperties.getProviders().get("google").getPreset()).isEqualTo(LlmPreset.GOOGLE);
        assertThat(llmProperties.getProviders().get("google").getPreset().protocol())
                .isEqualTo(LlmPreset.Protocol.GOOGLE_GEMINI);
        assertThat(llmProperties.getProviders().get("google").getBaseUrl())
                .isEqualTo("https://generativelanguage.googleapis.com/v1beta");

        ResolvedLlmRoute kimiRoute = llmRouter.resolveRoute("moonshotai/kimi-k3.1-pro");
        assertThat(kimiRoute.providerName()).isEqualTo("openrouter");
        assertThat(kimiRoute.targetModel()).isEqualTo("moonshotai/kimi-k3.1-pro");
        assertThat(kimiRoute.supportsVision()).isTrue();
        assertThat(kimiRoute.openRouterRouting()).isNotNull();
        assertThat(kimiRoute.openRouterRouting().order()).containsExactly("wafer", "relace");
        assertThat(kimiRoute.openRouterRouting().allowFallbacks()).isTrue();

        ResolvedLlmRoute sonnetRoute = llmRouter.resolveRoute("anthropic/claude-sonnet-5.5");
        assertThat(sonnetRoute.providerName()).isEqualTo("openrouter");
        assertThat(sonnetRoute.openRouterRouting()).isNull();
        assertThat(sonnetRoute.supportsVision()).isTrue();

        ResolvedLlmRoute textOnlyRoute = llmRouter.resolveRoute("text-only-model");
        assertThat(textOnlyRoute.providerName()).isEqualTo("openrouter");
        assertThat(textOnlyRoute.supportsVision()).isFalse();

        ResolvedLlmRoute directGoogle = llmRouter.resolveRoute("google:gemini-3.8-flash");
        assertThat(directGoogle.providerName()).isEqualTo("google");
        assertThat(directGoogle.targetModel()).isEqualTo("gemini-3.8-flash");

        assertThat(runnerProperties.resolvedZoneId()).isEqualTo(ZoneId.of("+03:00"));
        assertThat(runnerProperties.getOwnerProfilePath()).isEqualTo("config/owner-profile.md");
        assertThat(turnHandler).isInstanceOf(DialogTurnRunner.class);
    }
}
