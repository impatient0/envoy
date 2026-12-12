package com.impatient0.envoy.honcho;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.ContactMemoryProvider;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

class HonchoConfigurationSpringTest {

    // Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
    // WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    class WhenDisabledByDefault {

        @TempDir
        static Path tempDir;

        @DynamicPropertySource
        static void registerProps(DynamicPropertyRegistry registry) {
            registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("honcho-disabled.db"));
        }

        @Autowired
        private HonchoProperties properties;

        @Autowired
        private ContactMemoryProvider memoryProvider;

        @Autowired
        private ApplicationContext context;

        @Test
        void defaultsToNoopProviderAndDoesNotRegisterSyncBeans() {
            assertThat(properties.isEnabled()).isFalse();
            assertThat(properties.getWorkspaceId()).isEqualTo("envoy");
            assertThat(properties.getOwnerPeerId()).isEqualTo("owner");
            assertThat(properties.getEnvoyPeerId()).isEqualTo("envoy_proxy");
            assertThat(properties.getConnectTimeout()).isEqualTo(Duration.ofSeconds(3));
            assertThat(properties.getRequestTimeout()).isEqualTo(Duration.ofSeconds(10));
            assertThat(properties.getChatTimeout()).isEqualTo(Duration.ofSeconds(45));
            assertThat(memoryProvider).isNotInstanceOf(HonchoContactMemoryProvider.class);
            assertThat(context.getBeansOfType(PassiveHonchoSyncService.class)).isEmpty();
            assertThat(context.getBeansOfType(HonchoClient.class)).isEmpty();

            PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
            var friend = PolicyResolver.forStaticCatalog(catalog).resolve(101L, List.of("friend"));
            assertThat(memoryProvider.loadOnWake(101L, null, friend)).isEmpty();
        }
    }

    // Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
    // WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
    @Nested
    @SpringBootTest(
            webEnvironment = SpringBootTest.WebEnvironment.NONE,
            properties = {
                    "envoy.honcho.enabled=true",
                    "envoy.honcho.base-url=http://127.0.0.1:18999",
                    "envoy.honcho.api-key=secret-test-key",
                    "envoy.honcho.workspace-id=custom-ws",
                    "envoy.honcho.owner-peer-id=owner_custom",
                    "envoy.honcho.envoy-peer-id=envoy_custom",
                    "envoy.honcho.sync-initial-delay=10m"
            })
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    class WhenEnabled {

        @TempDir
        static Path tempDir;

        @DynamicPropertySource
        static void registerProps(DynamicPropertyRegistry registry) {
            registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("honcho-enabled.db"));
        }

        @Autowired
        private HonchoProperties properties;

        @Autowired
        private ContactMemoryProvider memoryProvider;

        @Autowired
        private PassiveHonchoSyncService syncService;

        @Autowired
        private HonchoClient honchoClient;

        @Test
        void bindsPropertiesActivatesHonchoProviderAndRedactsApiKey() {
            assertThat(properties.isEnabled()).isTrue();
            assertThat(properties.getBaseUrl()).isEqualTo("http://127.0.0.1:18999");
            assertThat(properties.getWorkspaceId()).isEqualTo("custom-ws");
            assertThat(properties.getOwnerPeerId()).isEqualTo("owner_custom");
            assertThat(properties.getEnvoyPeerId()).isEqualTo("envoy_custom");
            assertThat(properties.toString())
                    .doesNotContain("secret-test-key")
                    .contains("[REDACTED]");
            assertThat(memoryProvider).isInstanceOf(HonchoContactMemoryProvider.class);
            assertThat(honchoClient).isInstanceOf(HttpHonchoClient.class);
            assertThat(syncService).isNotNull();
        }
    }
}
