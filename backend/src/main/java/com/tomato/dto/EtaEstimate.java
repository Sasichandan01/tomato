package com.tomato.dto;

public record EtaEstimate(
        double distanceKm,
        int etaSeconds,
        double etaMinutes
) {
}
