package com.impatient0.envoy.policy;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.DefaultResourceLoader;

class ReloadingPolicyCatalogProviderTest {

    private final PolicyLoader loader = new PolicyLoader();

    @Test
    void hotReloadsAtomicallyOnMtimeChangeAndRetainsLastValidCatalogOnBrokenYaml(@TempDir Path tempDir)
            throws Exception {
        Path policyFile = tempDir.resolve("policies.yaml");
        String original = Files.readString(Path.of("config/policies.yaml"), StandardCharsets.UTF_8);
        Files.writeString(policyFile, original, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(1_000_000L));

        Clock fixedClock = Clock.fixed(Instant.parse("2026-11-29T12:00:00Z"), ZoneOffset.UTC);
        ReloadingPolicyCatalogProvider provider =
                ReloadingPolicyCatalogProvider.fromPath(policyFile, loader, fixedClock);
        PolicyResolver resolver = new PolicyResolver(provider);
        ToolpackShaper shaper = new ToolpackShaper(provider);

        assertThat(provider.isAutoReloading()).isTrue();
        assertThat(resolver.resolve(101L, List.of("friend")).model()).isEqualTo("moonshotai/kimi-k3.1-pro");
        assertThat(shaper.shapeTools(resolver.resolve(101L, List.of("friend"))))
                .contains("send_message");

        // 1. Modify YAML with a new mtime -> PolicyResolver & ToolpackShaper observe updated snapshot immediately.
        String updated = original
                .replace("model: moonshotai/kimi-k3.1-pro", "model: anthropic/claude-sonnet-5.5")
                .replace("hold_shape: 1.8", "hold_shape: 2.4")
                .replace("read_beat_min: 1200ms", "read_beat_min: 1500ms")
                .replace("read_beat_max: 4500ms", "read_beat_max: 5000ms")
                .replace("read_beat_cps: 35.0", "read_beat_cps: 45.0")
                .replace(
                        "chat_overrides: {}",
                        "chat_overrides:\n  101:\n    stt_model: openai/whisper-large-v3");
        Files.writeString(policyFile, updated, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(2_000_000L));

        ResolvedPolicy afterHotReload = resolver.resolve(101L, List.of("friend"));
        assertThat(afterHotReload.model()).isEqualTo("anthropic/claude-sonnet-5.5");
        assertThat(afterHotReload.sttModel()).isEqualTo("openai/whisper-large-v3");
        assertThat(provider.current().chatOverrides()).containsKey(101L);
        assertThat(provider.current().defaults().focus().holdShape()).isEqualTo(2.4);
        assertThat(provider.current().defaults().focus().readBeatMin()).isEqualTo(java.time.Duration.ofMillis(1500));
        assertThat(provider.current().defaults().focus().readBeatMax()).isEqualTo(java.time.Duration.ofMillis(5000));
        assertThat(provider.current().defaults().focus().readBeatCps()).isEqualTo(45.0);

        // 2. Write broken YAML with a new mtime -> logs warning, retains previous valid catalog untouched.
        Files.writeString(policyFile, "primary_profiles:\n  untagged: [broken", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(3_000_000L));

        ResolvedPolicy afterBrokenMtime = resolver.resolve(101L, List.of("friend"));
        assertThat(afterBrokenMtime.model()).isEqualTo("anthropic/claude-sonnet-5.5");
        assertThat(afterBrokenMtime.sttModel()).isEqualTo("openai/whisper-large-v3");

        // Explicit reload() also retains previous valid catalog and reports structured failure.
        PolicyCatalogProvider.ReloadResult failedResult = provider.reload();
        assertThat(failedResult.reloaded()).isFalse();
        assertThat(failedResult.changed()).isFalse();
        assertThat(failedResult.primaryProfiles()).isEqualTo(4);
        assertThat(failedResult.modifiers()).isEqualTo(5);
        assertThat(failedResult.chatOverrides()).isEqualTo(1);
        assertThat(failedResult.reloadedAt()).isEqualTo(Instant.parse("2026-11-29T12:00:00Z"));
        assertThat(failedResult.error()).contains("Invalid policy YAML");

        // 3. Fix YAML with a new mtime -> recovers cleanly on explicit reload() and mtime checks.
        String recovered = updated.replace("model: anthropic/claude-sonnet-5.5", "model: google/gemini-3-pro");
        Files.writeString(policyFile, recovered, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(4_000_000L));

        PolicyCatalogProvider.ReloadResult successResult = provider.reload();
        assertThat(successResult.reloaded()).isTrue();
        assertThat(successResult.changed()).isTrue();
        assertThat(successResult.error()).isNull();
        assertThat(resolver.resolve(101L, List.of("friend")).model()).isEqualTo("google/gemini-3-pro");

        // Re-running reload() without edits returns reloaded=true, changed=false.
        PolicyCatalogProvider.ReloadResult unchangedResult = provider.reload();
        assertThat(unchangedResult.reloaded()).isTrue();
        assertThat(unchangedResult.changed()).isFalse();
    }

    @Test
    void supportsSafeStaticModeForNonFileResources() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("config/policies.yaml"));
        ByteArrayResource resource = new ByteArrayResource(bytes);
        ReloadingPolicyCatalogProvider provider =
                ReloadingPolicyCatalogProvider.fromResource(resource, loader, Clock.systemUTC());

        assertThat(provider.isAutoReloading()).isFalse();
        assertThat(provider.current().primaryProfiles()).containsKey("untagged");
        PolicyCatalogProvider.ReloadResult result = provider.reload();
        assertThat(result.reloaded()).isTrue();
        assertThat(result.changed()).isFalse();
        assertThat(result.error()).isNull();
    }

    @Test
    void fromConfigPathResolvesFileUriIntoAutoReloadingMode(@TempDir Path tempDir) throws Exception {
        Path policyFile = tempDir.resolve("policies.yaml");
        Files.copy(Path.of("config/policies.yaml"), policyFile);
        ReloadingPolicyCatalogProvider provider = ReloadingPolicyCatalogProvider.fromConfigPath(
                policyFile.toUri().toString(), loader, new DefaultResourceLoader(), Clock.systemUTC());
        assertThat(provider.isAutoReloading()).isTrue();
    }
}
