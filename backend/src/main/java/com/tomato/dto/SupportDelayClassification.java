package com.tomato.dto;

import com.tomato.entity.DelayReason;

public record SupportDelayClassification(
        DelayReason reason,
        String summary
) {
}
