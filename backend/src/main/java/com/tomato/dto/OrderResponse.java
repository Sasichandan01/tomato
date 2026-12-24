package com.tomato.dto;

import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderResponse(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        UUID riderId,
        UUID batchId,
        OrderStatus status,
        PaymentStatus paymentStatus,
        BigDecimal total,
        Coordinates deliveryLocation,
        List<OrderItemResponse> items,
        Instant createdAt,
        Instant acceptedAt,
        Instant readyAt,
        Instant pickedUpAt,
        Instant deliveredAt,
        Instant cancelledAt
) {
    public static OrderResponse from(Order order) {
        List<OrderItemResponse> itemResponses = order.getItems().stream()
                .map(item -> new OrderItemResponse(item.getItemName(), item.getQuantity(), item.getUnitPrice()))
                .toList();
        return new OrderResponse(
                order.getId(),
                order.getCustomerId(),
                order.getRestaurantId(),
                order.getRiderId(),
                order.getBatchId(),
                order.getStatus(),
                order.getPaymentStatus(),
                order.getTotal(),
                new Coordinates(order.getDeliveryLat(), order.getDeliveryLng()),
                itemResponses,
                order.getCreatedAt(),
                order.getAcceptedAt(),
                order.getReadyAt(),
                order.getPickedUpAt(),
                order.getDeliveredAt(),
                order.getCancelledAt());
    }
}
