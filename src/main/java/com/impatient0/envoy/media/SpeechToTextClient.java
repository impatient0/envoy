package com.impatient0.envoy.media;

/**
 * Speech-to-text SPI for transcribing inbound Telegram voice notes, audio attachments, and extracted
 * {@code video_note}/{@code video} audio tracks (ADR 0004 §2).
 */
public interface SpeechToTextClient {

    TranscriptionResult transcribe(
            long chatId,
            long msgId,
            byte[] audioBytes,
            String format,
            String sttModel,
            boolean extractTone)
            throws InterruptedException;

    record TranscriptionResult(String transcript, String toneNote, String provider) {

        public TranscriptionResult {
            transcript = transcript == null ? "" : transcript.strip();
            toneNote = (toneNote == null || toneNote.isBlank()) ? null : toneNote.strip();
            provider = (provider == null || provider.isBlank()) ? "unknown" : provider.strip();
        }
    }
}
