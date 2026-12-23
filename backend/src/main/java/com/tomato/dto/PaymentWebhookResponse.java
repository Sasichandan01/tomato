package com.tomato.dto;

import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import java.util.UUID;

public record PaymentWebhookResponse(
        String status,
        String eventId,
        UUID orderId,
        OrderStatus orderStatus,
        PaymentStatus paymentStatus
) {
}

