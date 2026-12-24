package com.tomato.dto;

public record SurgeStatusResponse(
        double lat,
        double lng,
        long unassignedReadyOrders,
        int onlineNearbyRiders,
        double demandSupplyRatio,
        boolean surging,
        double activeSearchRadiusKm,
        double surgeThreshold,
        double loadPenaltyKm
) {
}
