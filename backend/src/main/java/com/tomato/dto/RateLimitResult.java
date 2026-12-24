package com.tomato.dto;

public record RateLimitResult(
        String bucket,
        boolean allowed,
        int limit,
        int remaining,
        long retryAfterSeconds
) {
}
