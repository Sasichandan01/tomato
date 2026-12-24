package com.tomato.event;

import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import java.time.Instant;
import java.util.UUID;

public record OrderTrackingChangedEvent(
        UUID orderId,
        OrderStatus status,
        PaymentStatus paymentStatus,
        UUID riderId,
        Instant updatedAt
) {
}
