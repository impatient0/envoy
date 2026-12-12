package com.impatient0.envoy.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.testsupport.MediaFixtures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JailedDocumentStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void failsClosedWhenRootUnconfiguredMissingRegularFileOrSymlink() throws Exception {
        assertThat(JailedDocumentStore.disabled().isAvailable()).isFalse();
        assertThatThrownBy(() -> JailedDocumentStore.disabled().listDocs())
                .isInstanceOf(JailedDocumentException.class);

        ToolsProperties.DocsJail missingCfg = new ToolsProperties.DocsJail();
        missingCfg.setRootDir(tempDir.resolve("does-not-exist").toString());
        JailedDocumentStore missingStore = MediaFixtures.jailedDocumentStore(missingCfg);
        assertThat(missingStore.isAvailable()).isFalse();
        assertThatThrownBy(() -> missingStore.readDoc("notes.txt"))
                .isInstanceOf(JailedDocumentException.class);

        Path regularFile = tempDir.resolve("not-a-dir.txt");
        Files.writeString(regularFile, "hello");
        ToolsProperties.DocsJail fileCfg = new ToolsProperties.DocsJail();
        fileCfg.setRootDir(regularFile.toString());
        assertThat(MediaFixtures.jailedDocumentStore(fileCfg).isAvailable()).isFalse();

        Path realDir = tempDir.resolve("real-dir");
        Files.createDirectory(realDir);
        Path symlinkRoot = tempDir.resolve("symlink-root");
        Files.createSymbolicLink(symlinkRoot, realDir);
        ToolsProperties.DocsJail symlinkCfg = new ToolsProperties.DocsJail();
        symlinkCfg.setRootDir(symlinkRoot.toString());
        assertThat(MediaFixtures.jailedDocumentStore(symlinkCfg).isAvailable()).isFalse();
    }

    @Test
    void listsDeterministicSortedSupportedFilesRespectingDepthMaxFilesHiddenAndSymlinks() throws Exception {
        Path jail = Files.createDirectory(tempDir.resolve("jail"));
        Path outside = Files.createDirectory(tempDir.resolve("outside"));
        Path outsideSecret = Files.writeString(outside.resolve("secret.txt"), "top secret");

        // Supported plain-text formats at various depths
        Files.writeString(jail.resolve("z-last.txt"), "z");
        Files.writeString(jail.resolve("README.MD"), "# Docs");
        Files.createDirectories(jail.resolve("a/b/c"));
        Files.writeString(jail.resolve("a/prices.csv"), "sku,price\n1,100");
        Files.writeString(jail.resolve("a/config.json"), "{}");
        Files.writeString(jail.resolve("a/spec.yaml"), "k: v");
        Files.writeString(jail.resolve("a/alt.yml"), "k: v2");
        Files.writeString(jail.resolve("a/b/c/depth4.md"), "depth 4 ok");

        // Exceeds maxDepth=4 (depth 5)
        Files.createDirectories(jail.resolve("a/b/c/d"));
        Files.writeString(jail.resolve("a/b/c/d/too-deep.md"), "depth 5");

        // Unsupported extensions & hidden dotfiles/dot-dirs
        Files.writeString(jail.resolve("contract.pdf"), "%PDF");
        Files.writeString(jail.resolve(".env"), "API_KEY=secret");
        Files.createDirectories(jail.resolve(".git"));
        Files.writeString(jail.resolve(".git/config.txt"), "git config");

        // Symlinked file & symlinked directory
        Files.createSymbolicLink(jail.resolve("link-file.txt"), outsideSecret);
        Files.createSymbolicLink(jail.resolve("link-dir"), outside);

        ToolsProperties.DocsJail cfg = new ToolsProperties.DocsJail();
        cfg.setRootDir(jail.toString());
        cfg.setMaxDepth(4);
        cfg.setMaxFiles(200);

        JailedDocumentStore store = MediaFixtures.jailedDocumentStore(cfg);
        assertThat(store.isAvailable()).isTrue();

        JailedDocumentStore.JailedDocListResult result = store.listDocs();
        assertThat(result.truncated()).isFalse();
        assertThat(result.documents())
                .extracting(JailedDocumentStore.JailedDocEntry::path)
                .containsExactly(
                        "README.MD",
                        "a/alt.yml",
                        "a/b/c/depth4.md",
                        "a/config.json",
                        "a/prices.csv",
                        "a/spec.yaml",
                        "z-last.txt");

        // Verify maxFiles deterministic cap
        cfg.setMaxFiles(3);
        JailedDocumentStore cappedStore = MediaFixtures.jailedDocumentStore(cfg);
        JailedDocumentStore.JailedDocListResult capped = cappedStore.listDocs();
        assertThat(capped.truncated()).isTrue();
        assertThat(capped.documents())
                .extracting(JailedDocumentStore.JailedDocEntry::path)
                .containsExactly("README.MD", "a/alt.yml", "a/b/c/depth4.md");
    }

    @Test
    void rejectsTraversalAbsoluteNulHiddenSymlinkAndUnsupportedReads() throws Exception {
        Path jail = Files.createDirectory(tempDir.resolve("jail"));
        Path outside = Files.createDirectory(tempDir.resolve("outside"));
        Path outsideSecret = Files.writeString(outside.resolve("secret.txt"), "outside");
        Files.writeString(jail.resolve("ok.md"), "ok");
        Files.createDirectories(jail.resolve("sub"));
        Files.writeString(jail.resolve("sub/nested.txt"), "nested");
        Files.writeString(jail.resolve(".env"), "SECRET=1");
        Files.createDirectories(jail.resolve(".hidden"));
        Files.writeString(jail.resolve(".hidden/doc.md"), "hidden");
        Files.writeString(jail.resolve("binary.bin"), "bin");

        // Symlink file (both external and internal targets) and symlink directory
        Files.createSymbolicLink(jail.resolve("ext-link.txt"), outsideSecret);
        Files.createSymbolicLink(jail.resolve("int-link.md"), jail.resolve("ok.md"));
        Files.createSymbolicLink(jail.resolve("link-dir"), outside);
        Files.createSymbolicLink(jail.resolve("int-link-dir"), jail.resolve("sub"));

        ToolsProperties.DocsJail cfg = new ToolsProperties.DocsJail();
        cfg.setRootDir(jail.toString());
        JailedDocumentStore store = MediaFixtures.jailedDocumentStore(cfg);

        List<String> rejectedPaths = List.of(
                "",
                "   ",
                "..",
                "../outside/secret.txt",
                "sub/../../outside/secret.txt",
                "./ok.md",
                "/etc/passwd",
                jail.resolve("ok.md").toString(),
                "ok.md\0.txt",
                "sub\\nested.txt",
                ".env",
                ".hidden/doc.md",
                "ext-link.txt",
                "int-link.md",
                "link-dir/secret.txt",
                "int-link-dir/nested.txt",
                "binary.bin",
                "sub",
                "missing.md");

        for (String badPath : rejectedPaths) {
            assertThatThrownBy(() -> store.readDoc(badPath))
                    .as("Expected rejection for path: %s", badPath)
                    .isInstanceOf(JailedDocumentException.class);
        }

        JailedDocumentStore.JailedDocReadResult valid = store.readDoc("sub/nested.txt");
        assertThat(valid.path()).isEqualTo("sub/nested.txt");
        assertThat(valid.truncated()).isFalse();
        assertThat(valid.framedContent()).isEqualTo("""
                <owner_reference_document path="sub/nested.txt">
                nested
                </owner_reference_document>""");
    }

    @Test
    void capsReadsToMaxReadBytesWithExplicitTruncationAndUtf8BoundarySafety() throws Exception {
        Path jail = Files.createDirectory(tempDir.resolve("jail"));
        // "Привет" = 12 UTF-8 bytes (2 bytes per Cyrillic char); cap at 5 bytes -> "Пр" (4 bytes), no replacement char
        Files.write(jail.resolve("cyrillic.txt"), "Привет".getBytes(StandardCharsets.UTF_8));

        ToolsProperties.DocsJail cfg = new ToolsProperties.DocsJail();
        cfg.setRootDir(jail.toString());
        cfg.setMaxReadBytes(5);
        JailedDocumentStore store = MediaFixtures.jailedDocumentStore(cfg);

        JailedDocumentStore.JailedDocReadResult read = store.readDoc("cyrillic.txt");
        assertThat(read.truncated()).isTrue();
        assertThat(read.framedContent())
                .startsWith("<owner_reference_document path=\"cyrillic.txt\">\nПр\n[TRUNCATED:")
                .endsWith("</owner_reference_document>")
                .doesNotContain("\uFFFD");
    }

    @Test
    void supportsPluggableExtractorSpiWithoutChangingStore() throws Exception {
        Path jail = Files.createDirectory(tempDir.resolve("jail"));
        Files.writeString(jail.resolve("brochure.pdf"), "stub");

        JailedDocContentExtractor mockPdfExtractor = new JailedDocContentExtractor() {
            @Override
            public boolean supportsExtension(String normalizedExtension) {
                return ".pdf".equals(normalizedExtension);
            }

            @Override
            public ExtractedDocContent extract(Path canonicalFile, int maxReadBytes) {
                return new ExtractedDocContent("Extracted PDF text", false);
            }
        };

        ToolsProperties.DocsJail cfg = new ToolsProperties.DocsJail();
        cfg.setRootDir(jail.toString());
        JailedDocumentStore store = new JailedDocumentStore(
                cfg, List.of(new PlainTextJailedDocExtractor(), mockPdfExtractor));

        assertThat(store.listDocs().documents())
                .extracting(JailedDocumentStore.JailedDocEntry::path)
                .containsExactly("brochure.pdf");
        assertThat(store.readDoc("brochure.pdf").framedContent())
                .contains("Extracted PDF text")
                .startsWith("<owner_reference_document path=\"brochure.pdf\">");
    }
}
