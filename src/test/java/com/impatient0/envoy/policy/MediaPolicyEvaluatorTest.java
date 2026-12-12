package com.impatient0.envoy.policy;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class MediaPolicyEvaluatorTest {

    private final PolicyLoader loader = new PolicyLoader();
    private final PolicyCatalog catalog = loader.load(Path.of("config/policies.yaml"));
    private final PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalog);
    private final MediaPolicyEvaluator evaluator = new MediaPolicyEvaluator();

    @Test
    void ignoresAllMediaForUntaggedContacts() {
        ResolvedPolicy untagged = resolver.resolve(1L, List.of());

        MediaEvaluation eval = evaluator.evaluate(
                untagged, MediaMetadata.of("photo", null, 1024L, "image/jpeg", "pic.jpg"));
        assertThat(eval.action()).isEqualTo(MediaAction.IGNORE);
        assertThat(eval.route()).isEqualTo(MediaRoute.NONE);
    }

    @Test
    void routesPhotosAndVoiceAndVideoNotesWithinAndAboveCaps() {
        ResolvedPolicy friend = resolver.resolve(2L, List.of("friend"));

        MediaEvaluation photoOk = evaluator.evaluate(
                friend, MediaMetadata.of("photo", null, 500_000L, "image/jpeg", null));
        assertThat(photoOk.action()).isEqualTo(MediaAction.PROCESS);
        assertThat(photoOk.route()).isEqualTo(MediaRoute.STATIC_IMAGE_VISION);

        MediaEvaluation photoOversize = evaluator.evaluate(
                friend, MediaMetadata.of("photo", null, 50_000_000L, "image/jpeg", null));
        assertThat(photoOversize.action()).isEqualTo(MediaAction.DECLINE_NATURALLY);

        MediaEvaluation voiceOk = evaluator.evaluate(
                friend, MediaMetadata.of("voice", 42.0, 128_000L, "audio/ogg", null));
        assertThat(voiceOk.action()).isEqualTo(MediaAction.PROCESS);
        assertThat(voiceOk.route()).isEqualTo(MediaRoute.AUDIO_STT);

        MediaEvaluation voiceTooLong = evaluator.evaluate(
                friend, MediaMetadata.of("voice", 360.0, 128_000L, "audio/ogg", null));
        assertThat(voiceTooLong.action()).isEqualTo(MediaAction.ESCALATE);

        MediaEvaluation videoNoteOk = evaluator.evaluate(
                friend, MediaMetadata.of("video_note", 30.0, 2_000_000L, "video/mp4", null));
        assertThat(videoNoteOk.action()).isEqualTo(MediaAction.PROCESS);
        assertThat(videoNoteOk.route()).isEqualTo(MediaRoute.AUDIO_STT);
    }

    @Test
    void routesOversizedVideoToEscalateWithThumbnailAndHandlesAnimatedStickersWithoutStaticVision() {
        ResolvedPolicy client = resolver.resolve(3L, List.of("client"));

        MediaEvaluation shortVideo = evaluator.evaluate(
                client, MediaMetadata.of("video", 20.0, 5_000_000L, "video/mp4", "demo.mp4"));
        assertThat(shortVideo.action()).isEqualTo(MediaAction.PROCESS);
        assertThat(shortVideo.route()).isEqualTo(MediaRoute.VIDEO_KEYFRAMES);

        MediaEvaluation bigVideo = evaluator.evaluate(
                client, MediaMetadata.of("video", 120.0, 80_000_000L, "video/mp4", "big.mp4"));
        assertThat(bigVideo.action()).isEqualTo(MediaAction.ESCALATE);
        assertThat(bigVideo.route()).isEqualTo(MediaRoute.ESCALATION_THUMBNAIL);

        MediaEvaluation webpSticker = evaluator.evaluate(
                client, new MediaMetadata("sticker", null, 30_000L, "image/webp", "sticker.webp", ":wave:"));
        assertThat(webpSticker.action()).isEqualTo(MediaAction.PROCESS);
        assertThat(webpSticker.route()).isEqualTo(MediaRoute.STATIC_IMAGE_VISION);

        MediaEvaluation tgsSticker = evaluator.evaluate(
                client, new MediaMetadata("sticker", null, 15_000L, "application/x-tgsticker", "anim.tgs", ":fire:"));
        assertThat(tgsSticker.action()).isEqualTo(MediaAction.PROCESS);
        assertThat(tgsSticker.route()).isEqualTo(MediaRoute.STICKER_EMOJI_ONLY);

        MediaEvaluation webmSticker = evaluator.evaluate(
                client, new MediaMetadata("sticker", null, 40_000L, "video/webm", "anim.webm", ":smile:"));
        assertThat(webmSticker.action()).isEqualTo(MediaAction.PROCESS);
        assertThat(webmSticker.route()).isEqualTo(MediaRoute.STICKER_EMOJI_ONLY);
    }

    @Test
    void enforcesAllowlistedDocumentsAndFailsClosedOnArchivesAndExecutables() {
        ResolvedPolicy client = resolver.resolve(4L, List.of("client"));

        for (MediaMetadata safeDoc : List.of(
                MediaMetadata.of("document", null, 200_000L, "application/pdf", "contract.pdf"),
                MediaMetadata.of("document", null, 4_000L, "text/plain", "notes.txt"),
                MediaMetadata.of("document", null, 4_000L, "application/octet-stream", "README.md"),
                MediaMetadata.of("document", null, 8_000L, "text/csv", "prices.csv"),
                MediaMetadata.of(
                        "document",
                        null,
                        50_000L,
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        "spec.docx"),
                MediaMetadata.of(
                        "document",
                        null,
                        60_000L,
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                        "budget.xlsx"))) {
            MediaEvaluation result = evaluator.evaluate(client, safeDoc);
            assertThat(result.action()).isEqualTo(MediaAction.PROCESS);
            assertThat(result.route()).isEqualTo(MediaRoute.DOCUMENT_TEXT);
        }

        for (List<String> tags : List.of(
                List.of("friend", "shadow"),
                List.of("friend"),
                List.of("colleague"),
                List.of("client"))) {
            ResolvedPolicy profile = resolver.resolve(10L, tags);
            MediaEvaluation xlsxEval = evaluator.evaluate(
                    profile,
                    MediaMetadata.of(
                            "document",
                            null,
                            25_000L,
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                            "sheet.xlsx"));
            assertThat(xlsxEval.action()).as("Expected .xlsx PROCESS for %s", tags).isEqualTo(MediaAction.PROCESS);
            assertThat(xlsxEval.route()).isEqualTo(MediaRoute.DOCUMENT_TEXT);
        }

        MediaEvaluation oversizedPdf = evaluator.evaluate(
                client, MediaMetadata.of("document", null, 50_000_000L, "application/pdf", "huge.pdf"));
        assertThat(oversizedPdf.action()).isEqualTo(MediaAction.ESCALATE);

        for (MediaMetadata dangerous : List.of(
                MediaMetadata.of("document", null, 10_000L, "application/zip", "bundle.zip"),
                MediaMetadata.of("document", null, 10_000L, "application/x-msdownload", "installer.exe"),
                MediaMetadata.of("document", null, 10_000L, "text/plain", "archive.zip"),
                MediaMetadata.of("document", null, 10_000L, "application/x-msdownload", "readme.txt"),
                MediaMetadata.of("document", null, 10_000L, "application/octet-stream", "invoice.pdf.exe"),
                MediaMetadata.of("document", null, 10_000L, "application/octet-stream", "unknown.bin"),
                MediaMetadata.of("document", null, 10_000L, null, null))) {
            MediaEvaluation result = evaluator.evaluate(client, dangerous);
            assertThat(result.action()).isEqualTo(MediaAction.ESCALATE);
            assertThat(result.route()).isEqualTo(MediaRoute.NONE);
        }
    }
}
