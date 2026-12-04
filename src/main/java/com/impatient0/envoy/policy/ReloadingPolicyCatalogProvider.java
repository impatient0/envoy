package com.impatient0.envoy.policy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;

/**
 * {@link PolicyCatalogProvider} backed by an {@link AtomicReference} supporting automatic file
 * {@code mtime} hot-reload, explicit {@link #reload()}, and safe static mode for classpath resources
 * (ADR 0004 §1). On reload failure, logs a warning and retains the last valid {@link PolicyCatalog}.
 */
public final class ReloadingPolicyCatalogProvider implements PolicyCatalogProvider {

    private static final Logger log = LoggerFactory.getLogger(ReloadingPolicyCatalogProvider.class);

    private record Snapshot(PolicyCatalog catalog, String rawYaml) {}

    private final Path path;
    private final Resource resource;
    private final PolicyLoader loader;
    private final Clock clock;
    private final AtomicReference<Snapshot> snapshotRef;
    private final Object reloadLock = new Object();
    private volatile FileTime lastAttemptedMtime;
    private volatile boolean lastStatFailed;

    public ReloadingPolicyCatalogProvider(Path path, PolicyLoader loader) {
        this(path, loader, Clock.systemUTC());
    }

    public ReloadingPolicyCatalogProvider(Path path, PolicyLoader loader, Clock clock) {
        this.path = Objects.requireNonNull(path, "path must not be null");
        this.resource = null;
        this.loader = Objects.requireNonNull(loader, "loader must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Snapshot initial = loadFromPath(path, loader);
        this.snapshotRef = new AtomicReference<>(initial);
        this.lastAttemptedMtime = safeGetMtime(path);
    }

    public ReloadingPolicyCatalogProvider(Resource resource, PolicyLoader loader) {
        this(resource, loader, Clock.systemUTC());
    }

    public ReloadingPolicyCatalogProvider(Resource resource, PolicyLoader loader, Clock clock) {
        this.path = null;
        this.resource = Objects.requireNonNull(resource, "resource must not be null");
        this.loader = Objects.requireNonNull(loader, "loader must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Snapshot initial = loadFromResource(resource, loader);
        this.snapshotRef = new AtomicReference<>(initial);
        this.lastAttemptedMtime = null;
    }

    public static ReloadingPolicyCatalogProvider fromConfigPath(
            String configPath, PolicyLoader loader, ResourceLoader resourceLoader, Clock clock) {
        if (configPath == null || configPath.isBlank()) {
            throw new PolicyValidationException("envoy.policy.config-path must not be blank");
        }
        Objects.requireNonNull(loader, "loader must not be null");
        Objects.requireNonNull(resourceLoader, "resourceLoader must not be null");
        Objects.requireNonNull(clock, "clock must not be null");

        String trimmed = configPath.trim();
        if (trimmed.startsWith("classpath:")) {
            return new ReloadingPolicyCatalogProvider(resourceLoader.getResource(trimmed), loader, clock);
        }
        if (trimmed.startsWith("file:")) {
            Resource res = resourceLoader.getResource(trimmed);
            if (res.isFile()) {
                try {
                    return new ReloadingPolicyCatalogProvider(res.getFile().toPath(), loader, clock);
                } catch (IOException e) {
                    throw new PolicyValidationException("Failed to resolve policy file resource: " + trimmed, e);
                }
            }
            return new ReloadingPolicyCatalogProvider(res, loader, clock);
        }
        return new ReloadingPolicyCatalogProvider(Path.of(trimmed), loader, clock);
    }

    @Override
    public PolicyCatalog current() {
        if (path != null) {
            FileTime observed = safeGetMtime(path);
            if (observed != null && !observed.equals(lastAttemptedMtime)) {
                reloadIfMtimeChanged();
            }
        }
        return snapshotRef.get().catalog();
    }

    public String currentRawYaml() {
        return snapshotRef.get().rawYaml();
    }

    @Override
    public ReloadResult reload() {
        Instant now = clock.instant();
        synchronized (reloadLock) {
            Snapshot previous = snapshotRef.get();
            if (path == null) {
                // Classpath/static resource: safe static mode (attempting re-read when non-classpath URL if needed).
                try {
                    Snapshot loaded = loadFromResource(resource, loader);
                    snapshotRef.set(loaded);
                    return ReloadResult.success(!previous.catalog().equals(loaded.catalog()), loaded.catalog(), now);
                } catch (RuntimeException ex) {
                    String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                    log.warn("Static policy resource reload failed (retaining previous valid PolicyCatalog): {}", msg);
                    return ReloadResult.failure(previous.catalog(), now, msg);
                }
            }
            FileTime observed = safeGetMtime(path);
            try {
                Snapshot loaded = loadFromPath(path, loader);
                if (observed != null) {
                    lastAttemptedMtime = observed;
                }
                snapshotRef.set(loaded);
                boolean changed = !previous.catalog().equals(loaded.catalog());
                log.info(
                        "Explicitly reloaded policy catalog from {} (changed={}, primary_profiles={}, modifiers={}, chat_overrides={})",
                        path,
                        changed,
                        loaded.catalog().primaryProfiles().size(),
                        loaded.catalog().modifiers().size(),
                        loaded.catalog().chatOverrides().size());
                return ReloadResult.success(changed, loaded.catalog(), now);
            } catch (RuntimeException ex) {
                if (observed != null) {
                    lastAttemptedMtime = observed;
                }
                String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                log.warn(
                        "Policy reload failed for {} (retaining previous valid PolicyCatalog): {}",
                        path,
                        msg);
                return ReloadResult.failure(previous.catalog(), now, msg);
            }
        }
    }

    public boolean isAutoReloading() {
        return path != null;
    }

    private void reloadIfMtimeChanged() {
        synchronized (reloadLock) {
            FileTime observed = safeGetMtime(path);
            if (observed == null || observed.equals(lastAttemptedMtime)) {
                return;
            }
            lastAttemptedMtime = observed;
            try {
                Snapshot loaded = loadFromPath(path, loader);
                Snapshot previous = snapshotRef.getAndSet(loaded);
                if (!previous.catalog().equals(loaded.catalog())) {
                    log.info(
                            "Hot-reloaded policy catalog from {} on mtime change (primary_profiles={}, modifiers={}, chat_overrides={})",
                            path,
                            loaded.catalog().primaryProfiles().size(),
                            loaded.catalog().modifiers().size(),
                            loaded.catalog().chatOverrides().size());
                }
            } catch (RuntimeException ex) {
                log.warn(
                        "Policy mtime hot-reload failed for {} (retaining previous valid PolicyCatalog): {}",
                        path,
                        ex.getMessage());
            }
        }
    }

    private static Snapshot loadFromPath(Path filePath, PolicyLoader loader) {
        if (!Files.exists(filePath) || !Files.isRegularFile(filePath)) {
            throw new PolicyValidationException("Policy configuration file not found: " + filePath.toAbsolutePath());
        }
        try {
            String rawYaml = Files.readString(filePath, StandardCharsets.UTF_8);
            PolicyCatalog catalog = loader.loadYaml(rawYaml);
            return new Snapshot(catalog, rawYaml);
        } catch (IOException e) {
            throw new PolicyValidationException("Failed to read policy configuration file: " + filePath, e);
        }
    }

    private static Snapshot loadFromResource(Resource resource, PolicyLoader loader) {
        if (!resource.exists()) {
            throw new PolicyValidationException("Policy configuration resource not found: " + resource);
        }
        try (InputStream in = resource.getInputStream()) {
            String rawYaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            PolicyCatalog catalog = loader.loadYaml(rawYaml);
            return new Snapshot(catalog, rawYaml);
        } catch (IOException e) {
            throw new PolicyValidationException("Failed to read policy configuration resource: " + resource, e);
        }
    }

    private FileTime safeGetMtime(Path filePath) {
        try {
            FileTime mtime = Files.getLastModifiedTime(filePath);
            lastStatFailed = false;
            return mtime;
        } catch (IOException ex) {
            if (!lastStatFailed) {
                lastStatFailed = true;
                log.warn(
                        "Unable to stat policy configuration file {} (retaining previous valid PolicyCatalog): {}",
                        filePath,
                        ex.getMessage());
            }
            return null;
        }
    }
}
