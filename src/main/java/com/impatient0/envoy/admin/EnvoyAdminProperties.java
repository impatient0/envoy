package com.impatient0.envoy.admin;

import com.impatient0.envoy.state.ComposingHoldRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration properties for Envoy's authenticated Admin REST API and embedded Dashboard GUI
 * under {@code envoy.admin.*} (ADR 0007 §5–§6, ADR 0010 §3–§4). Redacts {@code token} in {@link #toString()}.
 */
@ConfigurationProperties(prefix = "envoy.admin")
public record EnvoyAdminProperties(
        String token,
        boolean uiEnabled,
        CookieSecureMode cookieSecure,
        Duration sessionTtl,
        Duration liveStreamHeartbeatInterval,
        Duration composingHoldTtl) {

    public static final Duration DEFAULT_SESSION_TTL = Duration.ofHours(24);
    public static final Duration DEFAULT_LIVE_STREAM_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);
    public static final Duration DEFAULT_COMPOSING_HOLD_TTL = ComposingHoldRegistry.DEFAULT_TTL;
    public static final Duration MAX_COMPOSING_HOLD_TTL = ComposingHoldRegistry.MAX_TTL;

    @ConstructorBinding
    public EnvoyAdminProperties(
            String token,
            @DefaultValue("true") boolean uiEnabled,
            @DefaultValue("auto") CookieSecureMode cookieSecure,
            @DefaultValue("24h") Duration sessionTtl,
            @DefaultValue("15s") Duration liveStreamHeartbeatInterval,
            @DefaultValue("30s") Duration composingHoldTtl) {
        this.token = token == null ? "" : token.strip();
        this.uiEnabled = uiEnabled;
        this.cookieSecure = cookieSecure == null ? CookieSecureMode.AUTO : cookieSecure;
        this.sessionTtl = sessionTtl == null ? DEFAULT_SESSION_TTL : sessionTtl;
        this.liveStreamHeartbeatInterval = liveStreamHeartbeatInterval == null
                ? DEFAULT_LIVE_STREAM_HEARTBEAT_INTERVAL
                : liveStreamHeartbeatInterval;
        this.composingHoldTtl = composingHoldTtl == null
                ? DEFAULT_COMPOSING_HOLD_TTL
                : composingHoldTtl;
        if (this.sessionTtl.isZero() || this.sessionTtl.isNegative()) {
            throw new IllegalArgumentException("envoy.admin.session-ttl must be positive");
        }
        if (this.liveStreamHeartbeatInterval.isZero() || this.liveStreamHeartbeatInterval.isNegative()) {
            throw new IllegalArgumentException("envoy.admin.live-stream-heartbeat-interval must be positive");
        }
        if (this.composingHoldTtl.isZero()
                || this.composingHoldTtl.isNegative()
                || this.composingHoldTtl.compareTo(MAX_COMPOSING_HOLD_TTL) > 0) {
            throw new IllegalArgumentException(
                    "envoy.admin.composing-hold-ttl must be positive and at most "
                            + MAX_COMPOSING_HOLD_TTL.toSeconds() + "s");
        }
    }

    public EnvoyAdminProperties(
            String token,
            boolean uiEnabled,
            CookieSecureMode cookieSecure,
            Duration sessionTtl,
            Duration liveStreamHeartbeatInterval) {
        this(
                token,
                uiEnabled,
                cookieSecure,
                sessionTtl,
                liveStreamHeartbeatInterval,
                DEFAULT_COMPOSING_HOLD_TTL);
    }

    public EnvoyAdminProperties(
            String token,
            boolean uiEnabled,
            CookieSecureMode cookieSecure,
            Duration sessionTtl) {
        this(
                token,
                uiEnabled,
                cookieSecure,
                sessionTtl,
                DEFAULT_LIVE_STREAM_HEARTBEAT_INTERVAL,
                DEFAULT_COMPOSING_HOLD_TTL);
    }

    public EnvoyAdminProperties(String token) {
        this(
                token,
                true,
                CookieSecureMode.AUTO,
                DEFAULT_SESSION_TTL,
                DEFAULT_LIVE_STREAM_HEARTBEAT_INTERVAL,
                DEFAULT_COMPOSING_HOLD_TTL);
    }

    public boolean hasToken() {
        return token != null && !token.isBlank();
    }

    /**
     * Resolves whether the {@code Secure} attribute should be set on {@code envoy_admin_session}
     * cookies for the given request (ADR 0007 §5).
     */
    public boolean resolveCookieSecure(HttpServletRequest request) {
        return switch (cookieSecure) {
            case TRUE -> true;
            case FALSE -> false;
            case AUTO -> request != null && (request.isSecure() || isForwardedHttps(request));
        };
    }

    private static boolean isForwardedHttps(HttpServletRequest request) {
        String forwardedProto = request.getHeader("X-Forwarded-Proto");
        if (forwardedProto == null || forwardedProto.isBlank()) {
            return false;
        }
        int comma = forwardedProto.indexOf(',');
        String first = (comma >= 0 ? forwardedProto.substring(0, comma) : forwardedProto).strip();
        return "https".equalsIgnoreCase(first);
    }

    @Override
    public String toString() {
        return "EnvoyAdminProperties["
                + "token=" + (hasToken() ? "[REDACTED]" : "<unset>")
                + ", uiEnabled=" + uiEnabled
                + ", cookieSecure=" + cookieSecure.wireValue()
                + ", sessionTtl=" + sessionTtl
                + ", liveStreamHeartbeatInterval=" + liveStreamHeartbeatInterval
                + ", composingHoldTtl=" + composingHoldTtl
                + "]";
    }

    public enum CookieSecureMode {
        AUTO("auto"),
        TRUE("true"),
        FALSE("false");

        private final String wireValue;

        CookieSecureMode(String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }

        public static CookieSecureMode fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                return AUTO;
            }
            String normalized = raw.strip().toLowerCase(Locale.ROOT);
            for (CookieSecureMode mode : values()) {
                if (mode.wireValue.equals(normalized)) {
                    return mode;
                }
            }
            throw new IllegalArgumentException(
                    "Invalid envoy.admin.cookie-secure '" + raw + "' (expected auto, true, or false)");
        }
    }
}
