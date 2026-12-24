package com.tomato.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import java.time.Instant;
import java.util.UUID;

public record SupportOrderFacts(
        @JsonProperty("order_id") UUID orderId,
        OrderStatus status,
        @JsonProperty("payment_status") PaymentStatus paymentStatus,
        @JsonProperty("restaurant_id") UUID restaurantId,
        @JsonProperty("restaurant_name") String restaurantName,
        @JsonProperty("rider_assigned") boolean riderAssigned,
        @JsonProperty("created_at") Instant createdAt,
        @JsonProperty("accepted_at") Instant acceptedAt,
        @JsonProperty("ready_at") Instant readyAt,
        @JsonProperty("picked_up_at") Instant pickedUpAt,
        @JsonProperty("delivered_at") Instant deliveredAt,
        @JsonProperty("cancelled_at") Instant cancelledAt,
        @JsonProperty("has_pending_offer") boolean hasPendingOffer,
        @JsonProperty("expired_offer_count") long expiredOfferCount
) {
}
