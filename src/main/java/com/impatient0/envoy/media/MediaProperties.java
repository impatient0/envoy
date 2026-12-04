package com.impatient0.envoy.media;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Infrastructure and logistics configuration for inbound media download, bounded {@code ffmpeg} preprocessing,
 * and async context-aware vision summarization under {@code envoy.media} (ADR 0004 §1–2).
 */
@ConfigurationProperties(prefix = "envoy.media")
public class MediaProperties {

    private Duration downloadTimeout = Duration.ofSeconds(15);
    private long downloadMaxBytes = 26_214_400L;
    private Ffmpeg ffmpeg = new Ffmpeg();
    private VisionSummary visionSummary = new VisionSummary();

    public Duration getDownloadTimeout() {
        return downloadTimeout;
    }

    public void setDownloadTimeout(Duration downloadTimeout) {
        this.downloadTimeout = (downloadTimeout == null || downloadTimeout.isNegative() || downloadTimeout.isZero())
                ? Duration.ofSeconds(15)
                : downloadTimeout;
    }

    public long getDownloadMaxBytes() {
        return downloadMaxBytes;
    }

    public void setDownloadMaxBytes(long downloadMaxBytes) {
        this.downloadMaxBytes = downloadMaxBytes <= 0 ? 26_214_400L : downloadMaxBytes;
    }

    public Ffmpeg getFfmpeg() {
        return ffmpeg;
    }

    public void setFfmpeg(Ffmpeg ffmpeg) {
        this.ffmpeg = ffmpeg == null ? new Ffmpeg() : ffmpeg;
    }

    public VisionSummary getVisionSummary() {
        return visionSummary;
    }

    public void setVisionSummary(VisionSummary visionSummary) {
        this.visionSummary = visionSummary == null ? new VisionSummary() : visionSummary;
    }

    public static class Ffmpeg {

        private String binary = "ffmpeg";
        private Duration timeout = Duration.ofSeconds(30);
        private int maxKeyframes = 4;
        private int maxFrameWidth = 1024;
        private int jpegQuality = 4;

        public String getBinary() {
            return binary;
        }

        public void setBinary(String binary) {
            this.binary = (binary == null || binary.isBlank()) ? "ffmpeg" : binary.strip();
        }

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = (timeout == null || timeout.isNegative() || timeout.isZero())
                    ? Duration.ofSeconds(30)
                    : timeout;
        }

        public int getMaxKeyframes() {
            return maxKeyframes;
        }

        public void setMaxKeyframes(int maxKeyframes) {
            this.maxKeyframes = maxKeyframes <= 0 ? 4 : maxKeyframes;
        }

        public int getMaxFrameWidth() {
            return maxFrameWidth;
        }

        public void setMaxFrameWidth(int maxFrameWidth) {
            this.maxFrameWidth = maxFrameWidth <= 0 ? 1024 : maxFrameWidth;
        }

        public int getJpegQuality() {
            return jpegQuality;
        }

        public void setJpegQuality(int jpegQuality) {
            this.jpegQuality = jpegQuality <= 0 ? 4 : Math.min(31, jpegQuality);
        }
    }

    public static class VisionSummary {

        private Duration timeout = Duration.ofSeconds(20);
        private int contextMessageCount = 8;

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = (timeout == null || timeout.isNegative() || timeout.isZero())
                    ? Duration.ofSeconds(20)
                    : timeout;
        }

        public int getContextMessageCount() {
            return contextMessageCount;
        }

        public void setContextMessageCount(int contextMessageCount) {
            this.contextMessageCount = contextMessageCount < 0 ? 8 : contextMessageCount;
        }
    }
}
