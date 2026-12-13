package com.impatient0.envoy.runner;

import com.impatient0.envoy.runner.PromptResourceLoader.ResolvedOwnerProfile;
import com.impatient0.envoy.state.ConfigOverride;
import com.impatient0.envoy.state.ConfigOverrideKey;
import com.impatient0.envoy.state.ConfigOverrideRepository;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Resolves and manages the live Block 1 Owner Profile across allowlisted SQLite
 * {@code config_overrides} and the read-only disk baseline at {@code envoy.runner.owner-profile-path},
 * caching disk reads by file {@code mtime} + size (ADR 0019 §1–§2).
 */
public final class OwnerProfileService {

    private static final String DEFAULT_ADMIN_ACTOR = "admin";

    private final ConfigOverrideRepository configOverrideRepository;
    private final RunnerProperties runnerProperties;
    private final CacheSessionStore cacheSessionStore;
    private final Clock clock;
    private final Object fileCacheLock = new Object();
    private CachedFileBaseline cachedFileBaseline;

    public OwnerProfileService(
            ConfigOverrideRepository configOverrideRepository,
            RunnerProperties runnerProperties,
            CacheSessionStore cacheSessionStore,
            Clock clock) {
        this.configOverrideRepository = Objects.requireNonNull(
                configOverrideRepository, "configOverrideRepository must not be null");
        this.runnerProperties = Objects.requireNonNull(
                runnerProperties, "runnerProperties must not be null");
        this.cacheSessionStore = Objects.requireNonNull(
                cacheSessionStore, "cacheSessionStore must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Resolves the live effective Block 1 Owner Profile and provenance ({@code "sqlite"},
     * {@code "file"}, or {@code "empty"}) for {@link PromptResourceLoader}.
     */
    public ResolvedOwnerProfile resolveEffective() {
        Optional<ConfigOverride> override = configOverrideRepository.findByKey(ConfigOverrideKey.OWNER_PROFILE);
        if (override.isPresent()) {
            // ADR 0019 §1: SQLite row (including empty string "") intentionally overrides/suppresses disk baseline.
            return new ResolvedOwnerProfile(override.get().valueText(), PromptResourceLoader.SOURCE_SQLITE);
        }
        DiskBaseline baseline = readDiskBaseline();
        String source = baseline.content().isBlank()
                ? PromptResourceLoader.SOURCE_EMPTY
                : PromptResourceLoader.SOURCE_FILE;
        return new ResolvedOwnerProfile(baseline.content(), source);
    }

    /**
     * Returns the full inspection snapshot including effective content, disk baseline, provenance,
     * token estimate, and currently active cache session count.
     */
    public OwnerProfileSnapshot inspect() {
        Optional<ConfigOverride> override = configOverrideRepository.findByKey(ConfigOverrideKey.OWNER_PROFILE);
        DiskBaseline baseline = readDiskBaseline();
        String effectiveContent;
        boolean overridden;
        String source;
        Instant updatedAt;
        String updatedBy;
        if (override.isPresent()) {
            ConfigOverride row = override.get();
            effectiveContent = row.valueText().trim();
            overridden = true;
            source = PromptResourceLoader.SOURCE_SQLITE;
            updatedAt = row.updatedAt();
            updatedBy = row.updatedBy();
        } else {
            effectiveContent = baseline.content();
            overridden = false;
            source = effectiveContent.isBlank()
                    ? PromptResourceLoader.SOURCE_EMPTY
                    : PromptResourceLoader.SOURCE_FILE;
            updatedAt = null;
            updatedBy = null;
        }
        int estimatedTokens = TokenEstimator.estimateTokens(effectiveContent);
        int activeCacheSessions = cacheSessionStore.activeCount();
        return new OwnerProfileSnapshot(
                effectiveContent,
                baseline.content(),
                baseline.exists(),
                overridden,
                source,
                updatedAt,
                updatedBy,
                estimatedTokens,
                activeCacheSessions);
    }

    /**
     * Persists the {@code owner_profile} SQLite override without touching {@code /app/config},
     * evicting active {@link CacheSession}s only when {@code evictActiveSessions} is {@code true}.
     */
    public OwnerProfileMutationResult saveOverride(
            String content, boolean evictActiveSessions, String updatedBy) {
        if (content == null) {
            throw new IllegalArgumentException("content must not be null");
        }
        String normalized = content.trim();
        String actor = (updatedBy == null || updatedBy.isBlank()) ? DEFAULT_ADMIN_ACTOR : updatedBy.strip();
        Instant now = clock.instant();
        configOverrideRepository.upsert(ConfigOverrideKey.OWNER_PROFILE, normalized, now, actor);
        int evictedSessions = evictActiveSessions ? cacheSessionStore.evictAll() : 0;
        return toMutationResult(inspect(), evictedSessions);
    }

    /**
     * Idempotently deletes the {@code owner_profile} SQLite override, restoring the disk baseline,
     * and evicts active {@link CacheSession}s only when {@code evictActiveSessions} is {@code true}.
     */
    public OwnerProfileMutationResult resetOverride(boolean evictActiveSessions) {
        configOverrideRepository.deleteByKey(ConfigOverrideKey.OWNER_PROFILE);
        int evictedSessions = evictActiveSessions ? cacheSessionStore.evictAll() : 0;
        return toMutationResult(inspect(), evictedSessions);
    }

    private DiskBaseline readDiskBaseline() {
        String rawPath = runnerProperties.getOwnerProfilePath();
        if (rawPath == null || rawPath.isBlank()) {
            synchronized (fileCacheLock) {
                cachedFileBaseline = null;
            }
            return DiskBaseline.ABSENT;
        }
        Path path = Path.of(rawPath.trim());
        synchronized (fileCacheLock) {
            try {
                if (!Files.isRegularFile(path)) {
                    cachedFileBaseline = null;
                    return DiskBaseline.ABSENT;
                }
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
                if (!attrs.isRegularFile()) {
                    cachedFileBaseline = null;
                    return DiskBaseline.ABSENT;
                }
                FileTime mtime = attrs.lastModifiedTime();
                long size = attrs.size();
                if (cachedFileBaseline != null
                        && cachedFileBaseline.path().equals(path)
                        && cachedFileBaseline.mtime().equals(mtime)
                        && cachedFileBaseline.size() == size) {
                    return new DiskBaseline(true, cachedFileBaseline.trimmedContent());
                }
                String content = Files.readString(path, StandardCharsets.UTF_8).trim();
                cachedFileBaseline = new CachedFileBaseline(path, mtime, size, content);
                return new DiskBaseline(true, content);
            } catch (NoSuchFileException ex) {
                cachedFileBaseline = null;
                return DiskBaseline.ABSENT;
            } catch (IOException ex) {
                throw new IllegalStateException("Failed to read owner profile file: " + path, ex);
            }
        }
    }

    private static OwnerProfileMutationResult toMutationResult(OwnerProfileSnapshot snapshot, int evictedSessions) {
        return new OwnerProfileMutationResult(
                snapshot.effectiveContent(),
                snapshot.baselineContent(),
                snapshot.baselineExists(),
                snapshot.overridden(),
                snapshot.source(),
                snapshot.updatedAt(),
                snapshot.updatedBy(),
                snapshot.estimatedTokens(),
                snapshot.activeCacheSessions(),
                evictedSessions);
    }

    private record CachedFileBaseline(Path path, FileTime mtime, long size, String trimmedContent) {}

    private record DiskBaseline(boolean exists, String content) {
        private static final DiskBaseline ABSENT = new DiskBaseline(false, "");
    }

    public record OwnerProfileSnapshot(
            String effectiveContent,
            String baselineContent,
            boolean baselineExists,
            boolean overridden,
            String source,
            Instant updatedAt,
            String updatedBy,
            int estimatedTokens,
            int activeCacheSessions) {}

    public record OwnerProfileMutationResult(
            String effectiveContent,
            String baselineContent,
            boolean baselineExists,
            boolean overridden,
            String source,
            Instant updatedAt,
            String updatedBy,
            int estimatedTokens,
            int activeCacheSessions,
            int evictedSessions) {}
}
