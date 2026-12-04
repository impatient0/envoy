package com.impatient0.envoy.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FfmpegMediaProcessorTest {

    @Test
    void extractsAudioWithExpectedFfmpegArgsAndCleansUpTempDir() throws Exception {
        MediaProperties props = new MediaProperties();
        props.getFfmpeg().setBinary("/usr/bin/ffmpeg-custom");
        props.getFfmpeg().setTimeout(Duration.ofSeconds(12));

        List<List<String>> capturedCommands = new ArrayList<>();
        List<Path> capturedTempDirs = new ArrayList<>();

        FfmpegMediaProcessor processor = new FfmpegMediaProcessor(props.getFfmpeg(), (cmd, timeout) -> {
            capturedCommands.add(cmd);
            assertThat(timeout).isEqualTo(Duration.ofSeconds(12));
            Path output = Path.of(cmd.getLast());
            capturedTempDirs.add(output.getParent());
            assertThat(Files.exists(Path.of(cmd.get(3)))).isTrue();
            Files.write(output, new byte[] {10, 20, 30});
            return new FfmpegMediaProcessor.ExecutionResult(
                    0,
                    "",
                    "[Parsed_volumedetect_0 @ 0x55] mean_volume: -24.5 dB\n"
                            + "[Parsed_volumedetect_0 @ 0x55] max_volume: -12.3 dB\n");
        });

        Optional<VideoMediaProcessor.ExtractedAudio> audio =
                processor.extractAudio(new byte[] {1, 2, 3}, ".mp4");

        assertThat(audio).isPresent();
        assertThat(audio.get().bytes()).containsExactly(10, 20, 30);
        assertThat(audio.get().format()).isEqualTo("mp3");
        assertThat(audio.get().mimeType()).isEqualTo("audio/mpeg");

        List<String> cmd = capturedCommands.getFirst();
        assertThat(cmd.getFirst()).isEqualTo("/usr/bin/ffmpeg-custom");
        assertThat(cmd).contains("-vn", "-f", "mp3");
        assertThat(cmd).containsSequence("-af", "volumedetect");
        assertThat(Files.exists(capturedTempDirs.getFirst())).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[Parsed_volumedetect_0 @ 0x55] max_volume: -91.0 dB\n",
        "[Parsed_volumedetect_0 @ 0x55] max_volume: -55.1 dB\n",
        "[Parsed_volumedetect_0 @ 0x55] max_volume: -inf dB\n"
    })
    void returnsEmptyWhenVolumedetectReportsEffectiveSilence(String stderr) throws Exception {
        MediaProperties props = new MediaProperties();
        List<Path> capturedTempDirs = new ArrayList<>();

        FfmpegMediaProcessor processor = new FfmpegMediaProcessor(props.getFfmpeg(), (cmd, timeout) -> {
            Path output = Path.of(cmd.getLast());
            capturedTempDirs.add(output.getParent());
            Files.write(output, new byte[] {10, 20, 30});
            return new FfmpegMediaProcessor.ExecutionResult(0, "", stderr);
        });

        Optional<VideoMediaProcessor.ExtractedAudio> audio =
                processor.extractAudio(new byte[] {1, 2, 3}, ".mp4");

        assertThat(audio).isEmpty();
        assertThat(Files.exists(capturedTempDirs.getFirst())).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[Parsed_volumedetect_0 @ 0x55] max_volume: -55.0 dB\n",
        "[Parsed_volumedetect_0 @ 0x55] max_volume: -18.4 dB\n",
        "",
        "[Parsed_volumedetect_0 @ 0x55] mean_volume: -30.0 dB\n",
        "[Parsed_volumedetect_0 @ 0x55] max_volume: nan dB\n"
    })
    void returnsAudioWhenAudibleOrWhenVolumedetectStatsMissingOrUnparseable(String stderr) throws Exception {
        MediaProperties props = new MediaProperties();
        List<Path> capturedTempDirs = new ArrayList<>();

        FfmpegMediaProcessor processor = new FfmpegMediaProcessor(props.getFfmpeg(), (cmd, timeout) -> {
            Path output = Path.of(cmd.getLast());
            capturedTempDirs.add(output.getParent());
            Files.write(output, new byte[] {10, 20, 30});
            return new FfmpegMediaProcessor.ExecutionResult(0, "", stderr);
        });

        Optional<VideoMediaProcessor.ExtractedAudio> audio =
                processor.extractAudio(new byte[] {1, 2, 3}, ".mp4");

        assertThat(audio).isPresent();
        assertThat(audio.get().bytes()).containsExactly(10, 20, 30);
        assertThat(Files.exists(capturedTempDirs.getFirst())).isFalse();
    }

    @Test
    void returnsEmptyGracefullyWhenVideoOrGifHasNoAudioStream() throws Exception {
        MediaProperties props = new MediaProperties();
        List<Path> capturedTempDirs = new ArrayList<>();

        FfmpegMediaProcessor processor = new FfmpegMediaProcessor(props.getFfmpeg(), (cmd, timeout) -> {
            capturedTempDirs.add(Path.of(cmd.getLast()).getParent());
            return new FfmpegMediaProcessor.ExecutionResult(
                    1, "", "Output file does not contain any stream");
        });

        assertThat(processor.extractAudio(new byte[] {1, 2, 3}, "gif")).isEmpty();
        assertThat(Files.exists(capturedTempDirs.getFirst())).isFalse();
    }

    @Test
    void extractsBoundedResizedKeyframesAndPropagatesTimeoutOrErrorsWithCleanup() throws Exception {
        MediaProperties props = new MediaProperties();
        props.getFfmpeg().setMaxKeyframes(3);
        props.getFfmpeg().setMaxFrameWidth(800);
        props.getFfmpeg().setJpegQuality(5);

        List<List<String>> capturedCommands = new ArrayList<>();
        List<Path> tempDirs = new ArrayList<>();

        FfmpegMediaProcessor processor = new FfmpegMediaProcessor(props.getFfmpeg(), (cmd, timeout) -> {
            capturedCommands.add(cmd);
            Path dir = Path.of(cmd.getLast()).getParent();
            tempDirs.add(dir);
            Files.write(dir.resolve("frame_01.jpg"), new byte[] {1});
            Files.write(dir.resolve("frame_02.jpg"), new byte[] {2, 2});
            Files.write(dir.resolve("frame_03.jpg"), new byte[] {3, 3, 3});
            Files.write(dir.resolve("frame_04.jpg"), new byte[] {4, 4, 4, 4});
            return new FfmpegMediaProcessor.ExecutionResult(0, "", "");
        });

        List<byte[]> frames = processor.extractKeyframes(new byte[] {9, 8, 7}, ".mp4", 12.0);
        assertThat(frames).hasSize(3);
        assertThat(frames.get(0)).containsExactly(1);
        assertThat(frames.get(2)).containsExactly(3, 3, 3);

        List<String> cmd = capturedCommands.getFirst();
        assertThat(cmd).contains("-an", "-frames:v", "3", "-q:v", "5");
        assertThat(cmd).anyMatch(arg -> arg.contains("fps=0.2500") && arg.contains("scale='min(800,iw)':-2"));
        assertThat(Files.exists(tempDirs.getFirst())).isFalse();

        // Timeout / failure still cleans up temp directory.
        List<Path> failedTempDirs = new ArrayList<>();
        FfmpegMediaProcessor failing = new FfmpegMediaProcessor(props.getFfmpeg(), (cmd2, timeout) -> {
            failedTempDirs.add(Path.of(cmd2.getLast()).getParent());
            throw new VideoMediaProcessor.MediaProcessingException("ffmpeg timed out");
        });
        assertThatThrownBy(() -> failing.extractKeyframes(new byte[] {1}, ".mp4", 5.0))
                .isInstanceOf(VideoMediaProcessor.MediaProcessingException.class)
                .hasMessageContaining("timed out");
        assertThat(Files.exists(failedTempDirs.getFirst())).isFalse();
    }
}
