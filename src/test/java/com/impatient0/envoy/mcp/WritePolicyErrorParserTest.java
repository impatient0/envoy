package com.impatient0.envoy.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WritePolicyErrorParserTest {

    @Test
    void classifiesHumanTakeoverActiveAsSilentAbortAcrossWrappedAndRawFormats() {
        WritePolicyErrorParser.ParsedToolError wrapped = WritePolicyErrorParser.parse(
                "Error executing tool send_message: [human_takeover_active] Owner sent manual reply");
        assertThat(wrapped.reason()).isEqualTo(WritePolicyReason.HUMAN_TAKEOVER_ACTIVE);
        assertThat(wrapped.rawReasonCode()).isEqualTo("human_takeover_active");
        assertThat(wrapped.detail()).isEqualTo("Owner sent manual reply");
        assertThat(wrapped.isSilentAbort()).isTrue();

        WritePolicyErrorParser.ParsedToolError raw =
                WritePolicyErrorParser.parse("[human_takeover_active] Active manual chat");
        assertThat(raw.reason()).isEqualTo(WritePolicyReason.HUMAN_TAKEOVER_ACTIVE);
        assertThat(raw.isSilentAbort()).isTrue();
    }

    @Test
    void classifiesNonTakeoverWritePolicyReasonsAsNonSilent() {
        assertReason("[read_only_mode] Global read-only switch", WritePolicyReason.READ_ONLY_MODE);
        assertReason(
                "Error executing tool send_message: [chat_not_allowed] Outside ALLOWED_CHAT_IDS",
                WritePolicyReason.CHAT_NOT_ALLOWED);
        assertReason("[contact_not_found] Missing contact", WritePolicyReason.CONTACT_NOT_FOUND);
        assertReason("[denylisted_chat] Service account", WritePolicyReason.DENYLISTED_CHAT);
        assertReason("[message_not_found] Missing msg", WritePolicyReason.MESSAGE_NOT_FOUND);
        assertReason("[message_already_deleted] Deleted", WritePolicyReason.MESSAGE_ALREADY_DELETED);
        assertReason("[message_not_daemon_origin] Human msg", WritePolicyReason.MESSAGE_NOT_DAEMON_ORIGIN);
        assertReason("[mutation_window_expired] Too old", WritePolicyReason.MUTATION_WINDOW_EXPIRED);
        assertReason("[media_unavailable] Expired media", WritePolicyReason.MEDIA_UNAVAILABLE);
        assertReason("[sticker_not_found] Unknown sticker_id", WritePolicyReason.STICKER_NOT_FOUND);
    }

    @Test
    void mapsUnrecognizedOrUnprefixedErrorsToUnknown() {
        WritePolicyErrorParser.ParsedToolError futureCode =
                WritePolicyErrorParser.parse("Error executing tool send_message: [rate_limited] slow down");
        assertThat(futureCode.reason()).isEqualTo(WritePolicyReason.UNKNOWN);
        assertThat(futureCode.rawReasonCode()).isEqualTo("rate_limited");
        assertThat(futureCode.detail()).isEqualTo("slow down");
        assertThat(futureCode.isSilentAbort()).isFalse();

        WritePolicyErrorParser.ParsedToolError plain =
                WritePolicyErrorParser.parse("Error executing tool pause_autonomy: reason must be non-empty");
        assertThat(plain.reason()).isEqualTo(WritePolicyReason.UNKNOWN);
        assertThat(plain.rawReasonCode()).isNull();
        assertThat(plain.isSilentAbort()).isFalse();
    }

    private static void assertReason(String text, WritePolicyReason expected) {
        WritePolicyErrorParser.ParsedToolError parsed = WritePolicyErrorParser.parse(text);
        assertThat(parsed.reason()).isEqualTo(expected);
        assertThat(parsed.isSilentAbort()).isFalse();
    }
}
