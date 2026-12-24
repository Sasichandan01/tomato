package com.tomato.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.entity.DelayReason;
import com.tomato.entity.OrderStatus;
import java.util.UUID;

public record SupportAskResponse(
        @JsonProperty("order_id") UUID orderId,
        String answer,
        OrderStatus status,
        @JsonProperty("delay_reason") DelayReason delayReason,
        @JsonProperty("delay_summary") String delaySummary,
        @JsonProperty("eta_minutes") double etaMinutes,
        String source,
        SupportFactsBundle facts
) {
}
