package com.tomato.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record SeedActorsRequest(
        @Min(0) @Max(500) int riders,
        @Min(0) @Max(500) int restaurants,
        @Min(0) @Max(500) int customers,
        @NotNull @Valid Coordinates near,
        @JsonProperty("rider_capacity") @Min(1) @Max(10) Integer riderCapacity
) {
}
