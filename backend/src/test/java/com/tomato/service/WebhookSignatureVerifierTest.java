package com.tomato.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tomato.exception.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class WebhookSignatureVerifierTest {

    private static final String SECRET = "test-webhook-secret";
    private static final long NOW_SECONDS = 1_766_460_000L;

    private WebhookSignatureVerifier verifier;

    @BeforeEach
    void setUp() {
        Clock fixedClock = Clock.fixed(Instant.ofEpochSecond(NOW_SECONDS), ZoneOffset.UTC);
        verifier = new WebhookSignatureVerifier(SECRET, 300, fixedClock);
    }

    private String sign(String secret, long timestamp, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(body);
        String hex = HexFormat.of().formatHex(mac.doFinal());
        return "t=" + timestamp + ",v1=" + hex;
    }

    @Test
    void constructorRejectsBlankSecret() {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_SECONDS), ZoneOffset.UTC);
        assertThrows(IllegalStateException.class, () -> new WebhookSignatureVerifier("   ", 300, clock));
    }

    @Test
    void constructorRejectsNonPositiveTolerance() {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_SECONDS), ZoneOffset.UTC);
        assertThrows(IllegalStateException.class, () -> new WebhookSignatureVerifier(SECRET, 0, clock));
    }

    @Test
    void validSignaturePassesAtCurrentTimeAndBoundaries() throws Exception {
        byte[] body = "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);

        assertDoesNotThrow(() -> verifier.verify(sign(SECRET, NOW_SECONDS, body), body));
        assertDoesNotThrow(() -> verifier.verify(sign(SECRET, NOW_SECONDS - 300, body), body));
        assertDoesNotThrow(() -> verifier.verify(sign(SECRET, NOW_SECONDS + 300, body), body));
    }

    @Test
    void wrongSecretReturns401() throws Exception {
        byte[] body = "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);
        String header = sign("wrong-secret", NOW_SECONDS, body);

        ApiException ex = assertThrows(ApiException.class, () -> verifier.verify(header, body));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
    }

    @Test
    void tamperedBodyReturns401() throws Exception {
        byte[] signedBody = "{\"id\":\"evt_1\",\"amount\":100}".getBytes(StandardCharsets.UTF_8);
        byte[] tamperedBody = "{\"id\":\"evt_1\",\"amount\":100 }".getBytes(StandardCharsets.UTF_8);
        String header = sign(SECRET, NOW_SECONDS, signedBody);

        ApiException ex = assertThrows(ApiException.class, () -> verifier.verify(header, tamperedBody));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
    }

    @Test
    void expiredTimestampReturns401() throws Exception {
        byte[] body = "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);
        String header = sign(SECRET, NOW_SECONDS - 301, body);

        ApiException ex = assertThrows(ApiException.class, () -> verifier.verify(header, body));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
    }

    @Test
    void futureTimestampBeyondToleranceReturns401() throws Exception {
        byte[] body = "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);
        String header = sign(SECRET, NOW_SECONDS + 301, body);

        ApiException ex = assertThrows(ApiException.class, () -> verifier.verify(header, body));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
    }

    @Test
    void missingOrMalformedHeadersReturn401() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);

        assertEquals(HttpStatus.UNAUTHORIZED,
                assertThrows(ApiException.class, () -> verifier.verify(null, body)).getStatus());
        assertEquals(HttpStatus.UNAUTHORIZED,
                assertThrows(ApiException.class, () -> verifier.verify("   ", body)).getStatus());
        assertEquals(HttpStatus.UNAUTHORIZED,
                assertThrows(ApiException.class, () -> verifier.verify("bad-header", body)).getStatus());
        assertEquals(HttpStatus.UNAUTHORIZED,
                assertThrows(ApiException.class, () -> verifier.verify("t=notanumber,v1=abc", body)).getStatus());
        assertEquals(HttpStatus.UNAUTHORIZED,
                assertThrows(ApiException.class, () -> verifier.verify("t=" + NOW_SECONDS, body)).getStatus());
        assertEquals(HttpStatus.UNAUTHORIZED,
                assertThrows(ApiException.class, () -> verifier.verify("v1=abcdef", body)).getStatus());
        assertEquals(HttpStatus.UNAUTHORIZED,
                assertThrows(ApiException.class,
                        () -> verifier.verify("t=" + NOW_SECONDS + ",t=" + NOW_SECONDS + ",v1=abc", body)).getStatus());
    }
}

