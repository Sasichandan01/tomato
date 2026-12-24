package com.tomato.dto;

import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import java.time.Instant;
import java.util.UUID;

public record OrderTrackingEvent(
        String eventType,
        UUID orderId,
        OrderStatus status,
        PaymentStatus paymentStatus,
        UUID riderId,
        Coordinates riderLocation,
        boolean riderOnline,
        Instant riderLastSeenAt,
        double distanceKm,
        int etaSeconds,
        double etaMinutes,
        Instant updatedAt
) {
}
