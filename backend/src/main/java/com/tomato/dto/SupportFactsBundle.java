package com.tomato.dto;

public record SupportFactsBundle(
        SupportOrderFacts order,
        SupportTrackingFacts tracking,
        SupportDelayClassification delay
) {
}
