package com.impatient0.envoy.state;

import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import javax.sql.DataSource;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.sqlite3.SQLitePlugin;
import org.jdbi.v3.sqlobject.SqlObjectPlugin;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.sqlite.SQLiteConfig;
import tools.jackson.databind.json.JsonMapper;

/**
 * Configures Envoy's local SQLite WAL operational store and Jdbi 3 repositories (ADR 0002).
 */
@Configuration
public class StateConfiguration {

    private static final String SQLITE_PREFIX = "jdbc:sqlite:";

    @Bean
    public DataSource dataSource(
            @Value("${spring.datasource.url:jdbc:sqlite:data/envoy.db}") String jdbcUrl,
            @Value("${spring.datasource.hikari.maximum-pool-size:4}") int maxPoolSize,
            @Value("${spring.datasource.hikari.pool-name:envoy-sqlite}") String poolName) {
        ensureParentDirectoryExists(jdbcUrl);

        // Enforce WAL, busy_timeout=5000, and foreign_keys=ON per physical SQLite connection (ADR 0002).
        SQLiteConfig sqliteConfig = new SQLiteConfig();
        sqliteConfig.setJournalMode(SQLiteConfig.JournalMode.WAL);
        sqliteConfig.setBusyTimeout(5000);
        sqliteConfig.enforceForeignKeys(true);
        sqliteConfig.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);

        HikariConfig hikariConfig = new HikariConfig();
        hikariConfig.setPoolName(poolName);
        hikariConfig.setDriverClassName("org.sqlite.JDBC");
        hikariConfig.setJdbcUrl(jdbcUrl);
        hikariConfig.setMaximumPoolSize(maxPoolSize);
        hikariConfig.setDataSourceProperties(sqliteConfig.toProperties());
        return new HikariDataSource(hikariConfig);
    }

    @Bean
    public Jdbi jdbi(DataSource dataSource) {
        Jdbi jdbi = Jdbi.create(new TransactionAwareDataSourceProxy(dataSource));
        jdbi.installPlugin(new SqlObjectPlugin());
        jdbi.installPlugin(new SQLitePlugin());
        jdbi.registerArgument(new InstantSqliteSupport.InstantArgumentFactory());
        jdbi.registerColumnMapper(Instant.class, new InstantSqliteSupport.InstantColumnMapper());
        return jdbi;
    }

    @Bean
    public HonchoWatermarkRepository honchoWatermarkRepository(Jdbi jdbi) {
        return jdbi.onDemand(HonchoWatermarkRepository.class);
    }

    @Bean
    public MediaArtifactRepository mediaArtifactRepository(Jdbi jdbi) {
        return jdbi.onDemand(MediaArtifactRepository.class);
    }

    @Bean
    public SurfacedAbortRepository surfacedAbortRepository(Jdbi jdbi) {
        return jdbi.onDemand(SurfacedAbortRepository.class);
    }

    @Bean
    public ScheduledWakeRepository scheduledWakeRepository(Jdbi jdbi) {
        return jdbi.onDemand(ScheduledWakeRepository.class);
    }

    @Bean
    public ShadowDraftRepository shadowDraftRepository(Jdbi jdbi) {
        return jdbi.onDemand(ShadowDraftRepository.class);
    }

    @Bean
    public MissionRepository missionRepository(Jdbi jdbi) {
        return jdbi.onDemand(MissionRepository.class);
    }

    @Bean
    public DirectiveRepository directiveRepository(Jdbi jdbi) {
        return jdbi.onDemand(DirectiveRepository.class);
    }

    @Bean
    public TurnTelemetryRepository turnTelemetryRepository(Jdbi jdbi) {
        return jdbi.onDemand(TurnTelemetryRepository.class);
    }

    @Bean
    public ChatSettingsRepository chatSettingsRepository(Jdbi jdbi) {
        return jdbi.onDemand(ChatSettingsRepository.class);
    }

    @Bean
    public PolicyOverrideRepository policyOverrideRepository(Jdbi jdbi) {
        return jdbi.onDemand(PolicyOverrideRepository.class);
    }

    @Bean
    public AdminContactFavoriteRepository adminContactFavoriteRepository(Jdbi jdbi) {
        return jdbi.onDemand(AdminContactFavoriteRepository.class);
    }

    @Bean
    public ChatStyleProfileRepository chatStyleProfileRepository(Jdbi jdbi) {
        return jdbi.onDemand(ChatStyleProfileRepository.class);
    }

    @Bean
    public StickerVisualCacheRepository stickerVisualCacheRepository(Jdbi jdbi) {
        return jdbi.onDemand(StickerVisualCacheRepository.class);
    }

    @Bean
    public ChatPragmaticsProfileRepository chatPragmaticsProfileRepository(Jdbi jdbi) {
        return jdbi.onDemand(ChatPragmaticsProfileRepository.class);
    }

    @Bean
    @ConditionalOnMissingBean(PolicyOverrideService.class)
    public PolicyOverrideService policyOverrideService(
            PolicyCatalogProvider policyCatalogProvider,
            PolicyOverrideRepository policyOverrideRepository,
            PolicyLoader policyLoader,
            Jdbi jdbi,
            ObjectProvider<JsonMapper> jsonMapperProvider,
            ObjectProvider<Clock> clockProvider) {
        if (!(policyCatalogProvider instanceof CompositePolicyCatalogProvider composite)) {
            throw new IllegalStateException(
                    "PolicyOverrideService requires CompositePolicyCatalogProvider, got: "
                            + policyCatalogProvider.getClass().getName());
        }
        JsonMapper jsonMapper = jsonMapperProvider.getIfAvailable(() -> JsonMapper.builder().build());
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        return new PolicyOverrideService(
                composite, policyOverrideRepository, policyLoader, jdbi, jsonMapper, clock);
    }

    @Bean
    @ConditionalOnMissingBean(ContactSettingsService.class)
    public ContactSettingsService contactSettingsService(
            ChatSettingsRepository chatSettingsRepository,
            PolicyResolver policyResolver,
            ObjectProvider<PolicyOverrideService> policyOverrideServiceProvider,
            ObjectProvider<ScheduledWakeService> wakeServiceProvider,
            Jdbi jdbi,
            ObjectProvider<JsonMapper> jsonMapperProvider,
            ObjectProvider<Clock> clockProvider) {
        JsonMapper jsonMapper = jsonMapperProvider.getIfAvailable(() -> JsonMapper.builder().build());
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        return new ContactSettingsService(
                chatSettingsRepository,
                policyResolver,
                policyOverrideServiceProvider.getIfAvailable(),
                jdbi,
                jsonMapper,
                clock,
                chatId -> {
                    ScheduledWakeService wakeService = wakeServiceProvider.getIfAvailable();
                    if (wakeService != null) {
                        wakeService.reclampPendingWakes(chatId);
                    }
                });
    }

    private static void ensureParentDirectoryExists(String jdbcUrl) {
        if (jdbcUrl == null || !jdbcUrl.startsWith(SQLITE_PREFIX)) {
            return;
        }
        String target = jdbcUrl.substring(SQLITE_PREFIX.length());
        int queryStart = target.indexOf('?');
        if (queryStart >= 0) {
            target = target.substring(0, queryStart);
        }
        if (target.isBlank() || ":memory:".equals(target) || target.startsWith("file:")) {
            return;
        }
        Path parent = Path.of(target).toAbsolutePath().getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to create SQLite directory: " + parent, e);
            }
        }
    }
}
