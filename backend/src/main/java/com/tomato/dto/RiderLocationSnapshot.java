package com.tomato.dto;

import java.time.Instant;
import java.util.UUID;

public record RiderLocationSnapshot(
        UUID riderId,
        double lat,
        double lng,
        Instant lastSeenAt,
        boolean online
) {
}
