package com.tomato.service;

import com.tomato.exception.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Verifies {@code X-Signature: t=<unix>,v1=<hex>} using HMAC-SHA256 over {@code "<t>.<rawBody>"}.
 * Enforces a ±tolerance replay window and constant-time comparison ({@link MessageDigest#isEqual})
 * against the untouched raw request bytes.
 */
@Component
public class WebhookSignatureVerifier {

    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final byte[] secretBytes;
    private final long toleranceSeconds;
    private final Clock clock;

    @Autowired
    public WebhookSignatureVerifier(
            @Value("${app.payment.webhook-secret:}") String secret,
            @Value("${app.payment.webhook-tolerance-seconds:300}") long toleranceSeconds) {
        this(secret, toleranceSeconds, Clock.systemUTC());
    }

    WebhookSignatureVerifier(String secret, long toleranceSeconds, Clock clock) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("PAYMENT_WEBHOOK_SECRET must be set");
        }
        if (toleranceSeconds <= 0) {
            throw new IllegalStateException("app.payment.webhook-tolerance-seconds must be positive");
        }
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.toleranceSeconds = toleranceSeconds;
        this.clock = clock;
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Missing X-Signature header");
        }

        ParsedSignature parsed = parseHeader(signatureHeader);
        long nowSeconds = clock.instant().getEpochSecond();
        if (parsed.timestampSeconds() < nowSeconds - toleranceSeconds
                || parsed.timestampSeconds() > nowSeconds + toleranceSeconds) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Webhook signature timestamp outside tolerance");
        }

        String expectedHex = computeHmacHex(parsed.timestampRaw(), rawBody == null ? new byte[0] : rawBody);
        byte[] expectedBytes = expectedHex.getBytes(StandardCharsets.US_ASCII);
        byte[] providedBytes = parsed.signatureHex().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII);

        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Invalid webhook signature");
        }
    }

    private ParsedSignature parseHeader(String header) {
        String timestampRaw = null;
        String signatureHex = null;

        for (String part : header.split(",", -1)) {
            String trimmed = part.trim();
            int equalsIndex = trimmed.indexOf('=');
            if (equalsIndex <= 0 || equalsIndex == trimmed.length() - 1) {
                throw new ApiException(HttpStatus.UNAUTHORIZED, "Malformed X-Signature header");
            }
            String key = trimmed.substring(0, equalsIndex).trim();
            String value = trimmed.substring(equalsIndex + 1).trim();
            if ("t".equals(key)) {
                if (timestampRaw != null) {
                    throw new ApiException(HttpStatus.UNAUTHORIZED, "Duplicate timestamp in X-Signature header");
                }
                timestampRaw = value;
            } else if ("v1".equals(key)) {
                if (signatureHex != null) {
                    throw new ApiException(HttpStatus.UNAUTHORIZED, "Duplicate v1 signature in X-Signature header");
                }
                signatureHex = value;
            }
        }

        if (timestampRaw == null || signatureHex == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "X-Signature header must contain t and v1");
        }

        long timestampSeconds;
        try {
            timestampSeconds = Long.parseLong(timestampRaw);
        } catch (NumberFormatException ex) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Invalid timestamp in X-Signature header");
        }

        return new ParsedSignature(timestampRaw, timestampSeconds, signatureHex);
    }

    private String computeHmacHex(String timestampRaw, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALGORITHM));
            mac.update((timestampRaw + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 webhook signature", ex);
        }
    }

    private record ParsedSignature(String timestampRaw, long timestampSeconds, String signatureHex) {
    }
}

