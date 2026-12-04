package com.impatient0.envoy.media;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bounded {@code ffmpeg} {@link VideoMediaProcessor} implementation with an injectable {@link ProcessExecutor}
 * seam for deterministic offline testing and guaranteed temp-directory cleanup (ADR 0004 §2).
 */
public class FfmpegMediaProcessor implements VideoMediaProcessor {

    private static final Logger log = LoggerFactory.getLogger(FfmpegMediaProcessor.class);
    static final double SILENCE_THRESHOLD_DB = -55.0;
    private static final Pattern MAX_VOLUME_PATTERN = Pattern.compile(
            "max_volume:\\s*(-inf|[+-]?\\d+(?:\\.\\d+)?)\\s*dB",
            Pattern.CASE_INSENSITIVE);

    @FunctionalInterface
    public interface ProcessExecutor {
        ExecutionResult execute(List<String> command, Duration timeout) throws IOException, InterruptedException;
    }

    public record ExecutionResult(int exitCode, String stdout, String stderr) {
        public ExecutionResult {
            stdout = stdout == null ? "" : stdout;
            stderr = stderr == null ? "" : stderr;
        }
    }

    private final MediaProperties.Ffmpeg config;
    private final ProcessExecutor processExecutor;

    public FfmpegMediaProcessor(MediaProperties mediaProperties) {
        this(
                Objects.requireNonNull(mediaProperties, "mediaProperties must not be null").getFfmpeg(),
                FfmpegMediaProcessor::runSystemProcess);
    }

    public FfmpegMediaProcessor(MediaProperties.Ffmpeg config, ProcessExecutor processExecutor) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.processExecutor = Objects.requireNonNull(processExecutor, "processExecutor must not be null");
    }

    @Override
    public Optional<ExtractedAudio> extractAudio(byte[] mediaBytes, String inputExt) throws InterruptedException {
        Objects.requireNonNull(mediaBytes, "mediaBytes must not be null");
        if (mediaBytes.length == 0) {
            return Optional.empty();
        }
        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory("envoy-ffmpeg-audio-");
            Path inputFile = tempDir.resolve("input" + sanitizeExtension(inputExt));
            Path outputFile = tempDir.resolve("audio.mp3");
            Files.write(inputFile, mediaBytes);

            List<String> command = List.of(
                    config.getBinary(),
                    "-y",
                    "-i",
                    inputFile.toString(),
                    "-vn",
                    "-af",
                    "volumedetect",
                    "-ac",
                    "1",
                    "-ar",
                    "16000",
                    "-f",
                    "mp3",
                    outputFile.toString());

            ExecutionResult result = processExecutor.execute(command, config.getTimeout());
            if (result.exitCode() != 0) {
                if (indicatesMissingAudioStream(result.stderr())) {
                    return Optional.empty();
                }
                throw new MediaProcessingException(
                        "ffmpeg audio extraction failed with exitCode="
                                + result.exitCode()
                                + ": "
                                + truncate(result.stderr()));
            }
            if (!Files.exists(outputFile) || Files.size(outputFile) == 0L) {
                return Optional.empty();
            }
            // Skip cloud STT when volumedetect reports an effectively silent track
            // (max_volume < -55.0 dB, including -inf dB), and fail open if stats are
            // absent/unparseable so audible speech is never dropped (ADR 0004 §2).
            OptionalDouble maxVolumeDb = parseMaxVolumeDb(result.stderr());
            if (maxVolumeDb.isPresent() && maxVolumeDb.getAsDouble() < SILENCE_THRESHOLD_DB) {
                log.debug(
                        "Skipping silent extracted audio track (max_volume={} dB < {} dB)",
                        maxVolumeDb.getAsDouble(),
                        SILENCE_THRESHOLD_DB);
                return Optional.empty();
            }
            byte[] audioBytes = Files.readAllBytes(outputFile);
            return Optional.of(new ExtractedAudio(audioBytes, "mp3", "audio/mpeg"));
        } catch (IOException ex) {
            throw new MediaProcessingException("Failed during ffmpeg audio extraction: " + ex.getMessage(), ex);
        } finally {
            deleteRecursivelyQuietly(tempDir);
        }
    }

    @Override
    public List<byte[]> extractKeyframes(byte[] mediaBytes, String inputExt, Double durationSec)
            throws InterruptedException {
        Objects.requireNonNull(mediaBytes, "mediaBytes must not be null");
        if (mediaBytes.length == 0) {
            return List.of();
        }
        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory("envoy-ffmpeg-frames-");
            Path inputFile = tempDir.resolve("input" + sanitizeExtension(inputExt));
            Files.write(inputFile, mediaBytes);

            int maxFrames = Math.max(1, config.getMaxKeyframes());
            int targetFrames = (durationSec != null && durationSec > 0.0 && durationSec < 2.0)
                    ? Math.min(maxFrames, 2)
                    : maxFrames;

            String fpsExpr;
            if (durationSec != null && durationSec > 0.5) {
                double fps = Math.max(0.01, targetFrames / durationSec);
                fpsExpr = String.format(Locale.ROOT, "%.4f", fps);
            } else {
                fpsExpr = "2";
            }

            String vfExpr = "fps=" + fpsExpr + ",scale='min(" + config.getMaxFrameWidth() + ",iw)':-2";
            String outputPattern = tempDir.resolve("frame_%02d.jpg").toString();

            List<String> command = List.of(
                    config.getBinary(),
                    "-y",
                    "-i",
                    inputFile.toString(),
                    "-an",
                    "-vf",
                    vfExpr,
                    "-frames:v",
                    String.valueOf(maxFrames),
                    "-q:v",
                    String.valueOf(config.getJpegQuality()),
                    outputPattern);

            ExecutionResult result = processExecutor.execute(command, config.getTimeout());
            if (result.exitCode() != 0) {
                throw new MediaProcessingException(
                        "ffmpeg keyframe extraction failed with exitCode="
                                + result.exitCode()
                                + ": "
                                + truncate(result.stderr()));
            }

            List<Path> framePaths;
            try (Stream<Path> listing = Files.list(tempDir)) {
                framePaths = listing
                        .filter(Files::isRegularFile)
                        .filter(p -> {
                            String name = p.getFileName().toString();
                            return name.startsWith("frame_") && name.endsWith(".jpg");
                        })
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .limit(maxFrames)
                        .toList();
            }

            List<byte[]> frames = new ArrayList<>(framePaths.size());
            for (Path framePath : framePaths) {
                byte[] frameBytes = Files.readAllBytes(framePath);
                if (frameBytes.length > 0) {
                    frames.add(frameBytes);
                }
            }
            return List.copyOf(frames);
        } catch (IOException ex) {
            throw new MediaProcessingException("Failed during ffmpeg keyframe extraction: " + ex.getMessage(), ex);
        } finally {
            deleteRecursivelyQuietly(tempDir);
        }
    }

    static ExecutionResult runSystemProcess(List<String> command, Duration timeout)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        Process process = pb.start();
        CompletableFuture<String> stdoutFuture =
                CompletableFuture.supplyAsync(() -> readStreamQuietly(process.getInputStream()), Thread::startVirtualThread);
        CompletableFuture<String> stderrFuture =
                CompletableFuture.supplyAsync(() -> readStreamQuietly(process.getErrorStream()), Thread::startVirtualThread);

        try {
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                throw new MediaProcessingException("ffmpeg timed out after " + timeout);
            }
            return new ExecutionResult(process.exitValue(), stdoutFuture.join(), stderrFuture.join());
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            throw ex;
        }
    }

    private static String readStreamQuietly(InputStream in) {
        try (in) {
            byte[] bytes = in.readAllBytes();
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            return "";
        }
    }

    static OptionalDouble parseMaxVolumeDb(String stderr) {
        if (stderr == null || stderr.isBlank()) {
            return OptionalDouble.empty();
        }
        Matcher matcher = MAX_VOLUME_PATTERN.matcher(stderr);
        if (!matcher.find()) {
            return OptionalDouble.empty();
        }
        String token = matcher.group(1);
        if ("-inf".equalsIgnoreCase(token)) {
            return OptionalDouble.of(Double.NEGATIVE_INFINITY);
        }
        try {
            double parsed = Double.parseDouble(token);
            return Double.isNaN(parsed) ? OptionalDouble.empty() : OptionalDouble.of(parsed);
        } catch (NumberFormatException ex) {
            return OptionalDouble.empty();
        }
    }

    private static boolean indicatesMissingAudioStream(String stderr) {
        if (stderr == null || stderr.isBlank()) {
            return false;
        }
        String lower = stderr.toLowerCase(Locale.ROOT);
        return lower.contains("does not contain any stream")
                || lower.contains("matches no streams")
                || lower.contains("no audio");
    }

    private static String sanitizeExtension(String ext) {
        if (ext == null || ext.isBlank()) {
            return ".mp4";
        }
        String cleaned = ext.strip().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9.]", "");
        if (cleaned.isEmpty() || ".".equals(cleaned)) {
            return ".mp4";
        }
        return cleaned.startsWith(".") ? cleaned : "." + cleaned;
    }

    private static void deleteRecursivelyQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Best-effort temp cleanup.
                }
            });
        } catch (IOException ignored) {
            // Best-effort temp cleanup.
        }
    }

    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replace('\n', ' ').strip();
        return compact.length() <= 300 ? compact : compact.substring(0, 300) + "...";
    }
}
