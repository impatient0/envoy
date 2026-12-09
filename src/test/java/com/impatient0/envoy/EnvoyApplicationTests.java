package com.impatient0.envoy;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.media.ImageSummaryService;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.SpeechToTextClient;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.runner.EscalationHandler;
import com.impatient0.envoy.runner.HermesShadowDraftNotifier;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.runner.ShadowDraftNotifier;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService;
import com.impatient0.envoy.runner.StyleCuratorProperties;
import com.impatient0.envoy.runner.StealthEscalationHandler;
import com.impatient0.envoy.scheduler.SchedulerProperties;
import com.impatient0.envoy.webhook.HermesWebhookProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

// Close the Spring context and HikariDataSource before JUnit deletes @TempDir so SQLite
// WAL/SHM file handles (ADR 0002) are released deterministically prior to directory cleanup.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EnvoyApplicationTests {

    @TempDir
    static Path tempDir;

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void registerDatasource(DynamicPropertyRegistry registry) {
        Path dbFile = tempDir.resolve("nested/envoy-test.db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + dbFile.toAbsolutePath());
    }

    @Autowired
    private Jdbi jdbi;

    @Autowired
    @Qualifier("applicationTaskExecutor")
    private AsyncTaskExecutor taskExecutor;

    @Autowired
    private HermesWebhookProperties hermesWebhookProperties;

    @Autowired
    private RunnerProperties runnerProperties;

    @Autowired
    private StyleCuratorProperties styleCuratorProperties;

    @Autowired
    private EscalationHandler escalationHandler;

    @Autowired
    private ShadowDraftNotifier shadowDraftNotifier;

    @Autowired
    private SchedulerProperties schedulerProperties;

    @Autowired
    private PolicyCatalogProvider policyCatalogProvider;

    @Autowired
    private MediaProperties mediaProperties;

    @Autowired
    private TgCadenceMediaClient tgCadenceMediaClient;

    @Autowired
    private SpeechToTextClient speechToTextClient;

    @Autowired
    private VideoMediaProcessor videoMediaProcessor;

    @Autowired
    private ImageSummaryService imageSummaryService;

    @Autowired
    private InboundMediaPipeline inboundMediaPipeline;

    @Autowired
    private StickerEmojiPragmaticsService stickerEmojiPragmaticsService;

    @Test
    void wiresHermesWebhookAndStealthEscalationDefaults() {
        assertThat(hermesWebhookProperties.connectTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(hermesWebhookProperties.requestTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(hermesWebhookProperties.maxAttempts()).isEqualTo(3);
        assertThat(hermesWebhookProperties.retryBaseDelay()).isEqualTo(Duration.ofSeconds(1));

        assertThat(runnerProperties.getMaxInitialHistoryMessages()).isEqualTo(250);
        assertThat(runnerProperties.getSoftStallAllowedReasons())
                .containsExactlyElementsOf(RunnerProperties.DEFAULT_SOFT_STALL_ALLOWED_REASONS);
        assertThat(runnerProperties.getSoftStallPollInterval()).isEqualTo(Duration.ofSeconds(1));
        assertThat(runnerProperties.getSoftStallDrainTimeout()).isEqualTo(Duration.ofSeconds(60));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> runnerProperties.setMaxInitialHistoryMessages(0))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(styleCuratorProperties.getTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(styleCuratorProperties.getMaxOutputTokens()).isEqualTo(8192);
        assertThat(styleCuratorProperties.getMaxVisionSummariesPerRun()).isEqualTo(15);
        assertThat(stickerEmojiPragmaticsService).isNotNull();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> styleCuratorProperties.setMaxOutputTokens(0))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> styleCuratorProperties.setMaxVisionSummariesPerRun(-1))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(schedulerProperties.isEnabled()).isTrue();
        assertThat(schedulerProperties.getPollInterval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(schedulerProperties.getTokenRefreshMargin()).isEqualTo(Duration.ofSeconds(60));
        assertThat(schedulerProperties.getTokenTtlSec()).isEqualTo(900);

        PolicyCatalog.Defaults policyDefaults = policyCatalogProvider.current().defaults();
        assertThat(policyDefaults.availabilityJitter()).isEqualTo(Duration.ofMinutes(20));
        assertThat(policyDefaults.burstSettle().baseMin()).isEqualTo(Duration.ofSeconds(1));
        assertThat(policyDefaults.burstSettle().baseMax()).isEqualTo(Duration.ofMillis(2500));
        assertThat(policyDefaults.burstSettle().typingExtend()).isEqualTo(Duration.ofSeconds(4));
        assertThat(policyDefaults.burstSettle().maxWait()).isEqualTo(Duration.ofSeconds(20));
        assertThat(policyDefaults.burstSettle().mediaGrace()).isEqualTo(Duration.ofMillis(2500));
        assertThat(policyDefaults.focus().halfLife()).isEqualTo(Duration.ofSeconds(150));
        assertThat(policyDefaults.focus().peerMessageBoost()).isEqualTo(0.10);
        assertThat(policyDefaults.focus().earlyReadHeadroom()).isEqualTo(Duration.ofSeconds(45));
        assertThat(policyDefaults.urgentMinDelay()).isEqualTo(Duration.ofSeconds(1));
        assertThat(policyDefaults.urgentMaxDelay()).isEqualTo(Duration.ofSeconds(60));
        assertThat(policyDefaults.semanticClassifier().urgencyEnabled()).isFalse();
        assertThat(policyDefaults.semanticClassifier().pacingEnabled()).isFalse();
        assertThat(policyDefaults.semanticClassifier().pacingTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(policyDefaults.recentInChatWindow()).isEqualTo(Duration.ofSeconds(10));
        assertThat(policyDefaults.styleSampleTurns()).isEqualTo(8);
        assertThat(policyDefaults.sttModel()).isEqualTo("google/gemini-3-flash-preview");
        assertThat(policyDefaults.sttExtractTone()).isFalse();
        assertThat(policyDefaults.visionSummaryModel()).isEqualTo("same");
        assertThat(policyDefaults.initialHistoryBudgetTokens()).isEqualTo(20_000);
        assertThat(policyDefaults.dynamicContextBudgetTokens()).isEqualTo(35_000);

        assertThat(escalationHandler).isInstanceOf(StealthEscalationHandler.class);
        assertThat(shadowDraftNotifier).isInstanceOf(HermesShadowDraftNotifier.class);

        assertThat(mediaProperties.getDownloadTimeout()).isEqualTo(Duration.ofSeconds(15));
        assertThat(mediaProperties.getDownloadMaxBytes()).isEqualTo(26_214_400L);
        assertThat(mediaProperties.getFfmpeg().getBinary()).isEqualTo("ffmpeg");
        assertThat(mediaProperties.getFfmpeg().getTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(mediaProperties.getFfmpeg().getMaxKeyframes()).isEqualTo(4);
        assertThat(mediaProperties.getFfmpeg().getMaxFrameWidth()).isEqualTo(1024);
        assertThat(mediaProperties.getFfmpeg().getJpegQuality()).isEqualTo(4);
        assertThat(mediaProperties.getVisionSummary().getTimeout()).isEqualTo(Duration.ofSeconds(20));
        assertThat(mediaProperties.getVisionSummary().getContextMessageCount()).isEqualTo(8);
        assertThat(tgCadenceMediaClient).isNotNull();
        assertThat(speechToTextClient).isNotNull();
        assertThat(videoMediaProcessor).isNotNull();
        assertThat(imageSummaryService).isNotNull();
        assertThat(inboundMediaPipeline).isNotNull();
    }

    @Test
    void runsOnJava25WithVirtualThreadsEnabled() throws Exception {
        assertThat(Runtime.version().feature()).isGreaterThanOrEqualTo(25);

        CompletableFuture<Boolean> isVirtual = new CompletableFuture<>();
        taskExecutor.execute(() -> isVirtual.complete(Thread.currentThread().isVirtual()));
        assertThat(isVirtual.get()).isTrue();
    }

    @Test
    void configuresSqliteWalBusyTimeoutAndForeignKeys() {
        jdbi.useHandle(handle -> {
            String journalMode = handle.createQuery("PRAGMA journal_mode").mapTo(String.class).one();
            int busyTimeout = handle.createQuery("PRAGMA busy_timeout").mapTo(Integer.class).one();
            int foreignKeys = handle.createQuery("PRAGMA foreign_keys").mapTo(Integer.class).one();
            int synchronous = handle.createQuery("PRAGMA synchronous").mapTo(Integer.class).one();

            assertThat(journalMode).isEqualToIgnoringCase("wal");
            assertThat(busyTimeout).isEqualTo(5000);
            assertThat(foreignKeys).isEqualTo(1);
            assertThat(synchronous).isEqualTo(1); // NORMAL
        });
    }

    @Test
    void wireMockTestHarnessWorksOffline() throws Exception {
        wireMock.stubFor(get("/healthz").willReturn(aResponse().withStatus(200).withBody("ok")));

        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(wireMock.baseUrl() + "/healthz"))
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("ok");
        }
    }
}
