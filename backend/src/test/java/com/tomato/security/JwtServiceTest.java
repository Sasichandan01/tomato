package com.tomato.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.entity.Role;
import io.jsonwebtoken.JwtException;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseCookie;

class JwtServiceTest {

    private static final String TEST_SECRET = "this-is-a-test-secret-key-at-least-32-bytes";

    @Test
    void generateAndParseRoundTrip() {
        JwtService jwtService = new JwtService(TEST_SECRET, 60);
        UUID userId = UUID.randomUUID();

        String token = jwtService.generateToken(userId, Role.RIDER);
        AuthenticatedUser parsed = jwtService.parseToken(token);

        assertThat(parsed.id()).isEqualTo(userId);
        assertThat(parsed.role()).isEqualTo(Role.RIDER);
    }

    @Test
    void rejectsTamperedToken() {
        JwtService jwtService = new JwtService(TEST_SECRET, 60);
        String token = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);

        assertThatThrownBy(() -> jwtService.parseToken(token + "x"))
                .isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsShortSecret() {
        assertThatThrownBy(() -> new JwtService("too-short", 60))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes");
    }

    @Test
    void buildsAndClearsHttpOnlyAuthCookie() {
        JwtService jwtService = new JwtService(TEST_SECRET, 60, "access_token", true, "Lax");

        ResponseCookie authCookie = jwtService.buildAuthCookie("jwt-value");
        assertThat(authCookie.getName()).isEqualTo("access_token");
        assertThat(authCookie.getValue()).isEqualTo("jwt-value");
        assertThat(authCookie.isHttpOnly()).isTrue();
        assertThat(authCookie.isSecure()).isTrue();
        assertThat(authCookie.getSameSite()).isEqualTo("Lax");
        assertThat(authCookie.getPath()).isEqualTo("/");
        assertThat(authCookie.getMaxAge()).isEqualTo(Duration.ofMinutes(60));

        ResponseCookie cleared = jwtService.clearAuthCookie();
        assertThat(cleared.getName()).isEqualTo("access_token");
        assertThat(cleared.getValue()).isEmpty();
        assertThat(cleared.isHttpOnly()).isTrue();
        assertThat(cleared.getMaxAge()).isEqualTo(Duration.ZERO);
    }

    @Test
    void rejectsSameSiteNoneWithoutSecure() {
        assertThatThrownBy(() -> new JwtService(TEST_SECRET, 60, "access_token", false, "None"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cookie-secure");
    }
}
