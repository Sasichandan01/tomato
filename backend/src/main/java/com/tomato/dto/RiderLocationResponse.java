package com.tomato.dto;

import java.time.Instant;
import java.util.UUID;

public record RiderLocationResponse(
        UUID riderId,
        double lat,
        double lng,
        Instant updatedAt
) {
}
