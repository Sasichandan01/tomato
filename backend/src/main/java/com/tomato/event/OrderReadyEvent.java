package com.tomato.event;

import java.util.UUID;

public record OrderReadyEvent(UUID orderId) {
}
