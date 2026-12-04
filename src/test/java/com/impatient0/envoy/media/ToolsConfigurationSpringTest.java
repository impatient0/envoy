package com.impatient0.envoy.media;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

class ToolsConfigurationSpringTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(ToolsConfiguration.class);

    @Test
    void defaultsToUnavailableWhenDocsJailAndWebSearchUnconfigured() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(ToolsProperties.class);
            assertThat(context).hasSingleBean(JailedDocumentStore.class);
            assertThat(context).hasSingleBean(PdfJailedDocExtractor.class);
            assertThat(context).hasSingleBean(OfficeJailedDocExtractor.class);
            assertThat(context).hasSingleBean(PeerDocumentExtractor.class);
            assertThat(context).hasSingleBean(WebSearchClient.class);

            assertThat(context.getBean(JailedDocumentStore.class).isAvailable()).isFalse();
            assertThat(context.getBean(WebSearchClient.class).isAvailable()).isFalse();
        });
    }

    @Test
    void activatesBothToolsWhenConfiguredAndRedactsApiKey(@TempDir Path tempDir) throws Exception {
        Path jail = Files.createDirectory(tempDir.resolve("docs"));
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.createSheet("RateCard").createRow(0).createCell(0).setCellValue("Hourly");
            wb.write(out);
            Files.write(jail.resolve("rates.xlsx"), out.toByteArray());
        }

        contextRunner
                .withPropertyValues(
                        "envoy.tools.docs-jail.root-dir=" + jail.toAbsolutePath(),
                        "envoy.tools.web-search.enabled=true",
                        "envoy.tools.web-search.provider=tavily",
                        "envoy.tools.web-search.api-key=tvly-test-secret",
                        "envoy.tools.web-search.max-results=3")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JailedDocumentStore store = context.getBean(JailedDocumentStore.class);
                    assertThat(store.isAvailable()).isTrue();
                    assertThat(store.listDocs().documents())
                            .extracting(JailedDocumentStore.JailedDocEntry::path)
                            .containsExactly("rates.xlsx");
                    assertThat(store.readDoc("rates.xlsx").framedContent()).contains("Hourly");

                    WebSearchClient searchClient = context.getBean(WebSearchClient.class);
                    assertThat(searchClient).isInstanceOf(TavilyWebSearchClient.class);
                    assertThat(searchClient.isAvailable()).isTrue();
                    assertThat(context.getBean(ToolsProperties.class).toString())
                            .doesNotContain("tvly-test-secret")
                            .contains("[REDACTED]");
                });
    }

    @Test
    void failsFastOnUnsupportedEnabledWebSearchProvider() {
        contextRunner
                .withPropertyValues(
                        "envoy.tools.web-search.enabled=true",
                        "envoy.tools.web-search.provider=unsupported_engine",
                        "envoy.tools.web-search.api-key=some-key")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class);
                });
    }
}
