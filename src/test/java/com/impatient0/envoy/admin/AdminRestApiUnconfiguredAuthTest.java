package com.impatient0.envoy.admin;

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
class AdminRestApiUnconfiguredAuthTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("admin-unconfigured.db").toAbsolutePath());
        registry.add("envoy.admin.token", () -> "");
        registry.add("envoy.mcp-server.token", () -> "mcp-only-token");
        registry.add("envoy.scheduler.enabled", () -> "false");
        registry.add("envoy.missions.deadline-sweep-enabled", () -> "false");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private EnvoyAdminProperties adminProperties;

    @Test
    void failsClosedWith503OnAllAdminApiRoutesWhenTokenBlank() throws Exception {
        assertThat(adminProperties.hasToken()).isFalse();

        HttpClient client = HttpClient.newHttpClient();

        HttpResponse<String> statusResp = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/admin/api/status"))
                        .header("Authorization", "Bearer mcp-only-token")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assert503WithStrictHeaders(statusResp);

        HttpResponse<String> sessionResp = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/admin/api/auth/session"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assert503WithStrictHeaders(sessionResp);

        HttpResponse<String> loginResp = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/admin/api/auth/login"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"mcp-only-token\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assert503WithStrictHeaders(loginResp);

        HttpResponse<String> policiesResp = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/admin/api/policies"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assert503WithStrictHeaders(policiesResp);
    }

    private static void assert503WithStrictHeaders(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("\"error\"");
        assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(response.headers().firstValue("Referrer-Policy")).contains("no-referrer");
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
    }
}
