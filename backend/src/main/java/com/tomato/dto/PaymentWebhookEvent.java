package com.tomato.dto;

public record PaymentWebhookEvent(
        String id,
        String type,
        PaymentWebhookData data
) {
}

