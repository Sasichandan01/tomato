package com.tomato.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

public record SupportTrackingFacts(
        @JsonProperty("rider_assigned") boolean riderAssigned,
        @JsonProperty("rider_lat") Double riderLat,
        @JsonProperty("rider_lng") Double riderLng,
        @JsonProperty("rider_online") Boolean riderOnline,
        @JsonProperty("rider_last_seen_at") Instant riderLastSeenAt,
        @JsonProperty("distance_km") double distanceKm,
        @JsonProperty("eta_seconds") int etaSeconds,
        @JsonProperty("eta_minutes") double etaMinutes
) {
}
