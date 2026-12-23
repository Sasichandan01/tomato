package com.tomato.dto;

public record CreateOrderResult(OrderResponse order, boolean replayed) {
}
