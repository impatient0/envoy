package com.impatient0.envoy.mission;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

// Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
// WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EnvoyMcpServerUnconfiguredAuthTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("mcp-unconfigured.db").toAbsolutePath());
        registry.add("envoy.mcp-server.token", () -> "");
        registry.add("envoy.scheduler.enabled", () -> "false");
        registry.add("envoy.missions.deadline-sweep-enabled", () -> "false");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private EnvoyMcpServerProperties properties;

    @Test
    void failsClosedWith503WhenTokenBlankAndRedactsToString() throws Exception {
        EnvoyMcpServerProperties withSecret = new EnvoyMcpServerProperties("/mcp", "super-secret-token");
        assertThat(withSecret.toString()).doesNotContain("super-secret-token").contains("[REDACTED]");
        assertThat(properties.hasToken()).isFalse();

        HttpClient client = HttpClient.newHttpClient();
        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer anything")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("not configured");

        HttpResponse<String> metricsRoot = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/metrics"))
                        .header("Authorization", "Bearer anything")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(metricsRoot.statusCode()).isEqualTo(503);

        HttpResponse<String> metricsDetail = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/metrics/jvm.memory.used"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(metricsDetail.statusCode()).isEqualTo(503);

        HttpResponse<String> health = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body()).contains("\"UP\"");
    }
}
