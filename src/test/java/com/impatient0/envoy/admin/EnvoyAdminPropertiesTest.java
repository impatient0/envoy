package com.impatient0.envoy.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.testsupport.AdminTestFixtures;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class EnvoyAdminPropertiesTest {

    @Test
    void redactsTokenInToStringAndNormalizesWhitespace() {
        EnvoyAdminProperties props = AdminTestFixtures.adminProperties("  super-secret-admin-token  ");
        assertThat(props.hasToken()).isTrue();
        assertThat(props.token()).isEqualTo("super-secret-admin-token");
        assertThat(props.toString())
                .doesNotContain("super-secret-admin-token")
                .contains("[REDACTED]")
                .contains("uiEnabled=true")
                .contains("cookieSecure=auto")
                .contains("sessionTtl=PT24H")
                .contains("liveStreamHeartbeatInterval=PT15S");
        assertThat(props.liveStreamHeartbeatInterval()).isEqualTo(Duration.ofSeconds(15));

        EnvoyAdminProperties blank = AdminTestFixtures.adminProperties("   ");
        assertThat(blank.hasToken()).isFalse();
        assertThat(blank.toString()).contains("token=<unset>");
    }

    @Test
    void validatesPositiveSessionTtlAndHeartbeatInterval() {
        assertThatThrownBy(() -> AdminTestFixtures.adminProperties(
                        "secret", true, EnvoyAdminProperties.CookieSecureMode.AUTO, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AdminTestFixtures.adminProperties(
                        "secret", true, EnvoyAdminProperties.CookieSecureMode.AUTO, Duration.ofSeconds(-5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AdminTestFixtures.adminProperties(
                        "secret",
                        true,
                        EnvoyAdminProperties.CookieSecureMode.AUTO,
                        Duration.ofHours(1),
                        Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AdminTestFixtures.adminProperties(
                        "secret",
                        true,
                        EnvoyAdminProperties.CookieSecureMode.AUTO,
                        Duration.ofHours(1),
                        Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        EnvoyAdminProperties custom = AdminTestFixtures.adminProperties(
                "secret",
                true,
                EnvoyAdminProperties.CookieSecureMode.AUTO,
                Duration.ofHours(1),
                Duration.ofSeconds(10));
        assertThat(custom.liveStreamHeartbeatInterval()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void resolvesCookieSecureAcrossAutoTrueAndFalse() {
        EnvoyAdminProperties autoProps = AdminTestFixtures.adminProperties(
                "secret", true, EnvoyAdminProperties.CookieSecureMode.AUTO, Duration.ofHours(24));

        MockHttpServletRequest plainHttp = new MockHttpServletRequest();
        plainHttp.setSecure(false);
        assertThat(autoProps.resolveCookieSecure(plainHttp)).isFalse();

        MockHttpServletRequest directHttps = new MockHttpServletRequest();
        directHttps.setSecure(true);
        assertThat(autoProps.resolveCookieSecure(directHttps)).isTrue();

        MockHttpServletRequest forwardedHttps = new MockHttpServletRequest();
        forwardedHttps.setSecure(false);
        forwardedHttps.addHeader("X-Forwarded-Proto", "https");
        assertThat(autoProps.resolveCookieSecure(forwardedHttps)).isTrue();

        MockHttpServletRequest forwardedChain = new MockHttpServletRequest();
        forwardedChain.addHeader("X-Forwarded-Proto", "https, http");
        assertThat(autoProps.resolveCookieSecure(forwardedChain)).isTrue();

        EnvoyAdminProperties alwaysTrue = AdminTestFixtures.adminProperties(
                "secret", true, EnvoyAdminProperties.CookieSecureMode.TRUE, Duration.ofHours(24));
        assertThat(alwaysTrue.resolveCookieSecure(plainHttp)).isTrue();

        EnvoyAdminProperties alwaysFalse = AdminTestFixtures.adminProperties(
                "secret", true, EnvoyAdminProperties.CookieSecureMode.FALSE, Duration.ofHours(24));
        assertThat(alwaysFalse.resolveCookieSecure(directHttps)).isFalse();
        assertThat(alwaysFalse.resolveCookieSecure(forwardedHttps)).isFalse();
    }
}
