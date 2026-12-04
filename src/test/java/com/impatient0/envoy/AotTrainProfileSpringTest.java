package com.impatient0.envoy;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyOverrideService;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Verifies the isolated {@code aot-train} Spring profile boots cleanly with Flyway, SQLite WAL,
 * and policy loading without external credentials or network services (ADR 0002 §1).
 */
// Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
// WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
@SpringBootTest
@ActiveProfiles("aot-train")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AotTrainProfileSpringTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void registerDbPath(DynamicPropertyRegistry registry) {
        registry.add("ENVOY_AOT_TRAIN_DB", () -> tempDir.resolve("aot-train-test.db").toString());
    }

    @Autowired
    private PolicyCatalogProvider policyCatalogProvider;

    @Autowired
    private PolicyOverrideService policyOverrideService;

    @Test
    void aotTrainProfileBootsCleanly() {
        assertThat(policyCatalogProvider).isInstanceOf(CompositePolicyCatalogProvider.class);
        assertThat(policyCatalogProvider.current().primaryProfiles()).containsKey("untagged");
        assertThat(policyOverrideService.quarantineWarnings()).isEmpty();
    }
}
