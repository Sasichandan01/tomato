package com.tomato.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.util.UUID;

public record PaymentWebhookData(
        @JsonProperty("order_id") UUID orderId,
        BigDecimal amount
) {
}

