package com.tomato.dto;

import java.time.Instant;
import java.util.UUID;

public record RiderLocationMessage(
        UUID riderId,
        double lat,
        double lng,
        Instant updatedAt
) {
}
