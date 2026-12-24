package com.tomato.dto;

public record RateLimitBucket(
        String name,
        int capacity,
        int refillTokens,
        long refillPeriodSeconds
) {
    public RateLimitBucket {
        if (capacity <= 0 || refillTokens <= 0 || refillPeriodSeconds <= 0) {
            throw new IllegalStateException(
                    "Rate limit bucket '" + name + "' capacity, refillTokens, and refillPeriodSeconds must be positive");
        }
    }

    public long refillPeriodMillis() {
        return refillPeriodSeconds * 1000L;
    }
}
