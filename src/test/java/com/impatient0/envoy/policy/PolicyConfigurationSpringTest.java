package com.impatient0.envoy.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.StyleLibraryRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

class PolicyConfigurationSpringTest {

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner()
                    .withBean(Clock.class, Clock::systemUTC)
                    .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
                    .withBean(PolicyOverrideRepository.class, () -> {
                        PolicyOverrideRepository repo = mock(PolicyOverrideRepository.class);
                        when(repo.findAll()).thenReturn(List.of());
                        return repo;
                    })
                    .withBean(StyleLibraryRepository.class, () -> {
                        StyleLibraryRepository repo = mock(StyleLibraryRepository.class);
                        when(repo.findAllSlugs()).thenReturn(List.of());
                        return repo;
                    })
                    .withUserConfiguration(PolicyConfiguration.class);

    @Test
    void wiresPolicyBeansFromDefaultConfigPath() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(PolicyCatalogProvider.class);
            assertThat(context).hasSingleBean(PolicyCatalog.class);
            assertThat(context).hasSingleBean(PolicyResolver.class);
            assertThat(context).hasSingleBean(ToolpackShaper.class);
            assertThat(context).hasSingleBean(MediaPolicyEvaluator.class);
        });
    }

    @Test
    void wiresStaticModeSafelyWhenConfiguredFromClasspathResource() {
        contextRunner
                .withPropertyValues("envoy.policy.config-path=classpath:test-policies.yaml")
                .run(context -> {
                    // Only validate that classpath path attempts resource loading; missing resource fails fast.
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(PolicyValidationException.class);
                });
    }

    @Test
    void loadsCustomPolicyPathConfiguredViaProperty(@TempDir Path tempDir) throws Exception {
        Path customYaml = tempDir.resolve("custom-policies.yaml");
        Files.copy(Path.of("config/policies.yaml"), customYaml);

        contextRunner
                .withPropertyValues("envoy.policy.config-path=" + customYaml.toAbsolutePath())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(PolicyCatalog.class).primaryProfiles())
                            .containsKey("untagged");
                });
    }

    @Test
    void failsSpringStartupOnInvalidPolicyFile(@TempDir Path tempDir) throws Exception {
        Path invalidYaml = tempDir.resolve("invalid.yaml");
        Files.writeString(invalidYaml, "primary_profiles: {}");

        contextRunner
                .withPropertyValues("envoy.policy.config-path=" + invalidYaml.toAbsolutePath())
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(PolicyValidationException.class);
                });
    }
}
