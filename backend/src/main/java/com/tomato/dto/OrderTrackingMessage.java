package com.tomato.dto;

import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import java.time.Instant;
import java.util.UUID;

public record OrderTrackingMessage(
        UUID orderId,
        OrderStatus status,
        PaymentStatus paymentStatus,
        UUID riderId,
        Instant updatedAt
) {
}
