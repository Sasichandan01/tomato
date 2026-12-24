package com.tomato.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

public record SupportAskRequest(
        @JsonProperty("order_id") @NotNull UUID orderId,
        @NotBlank @Size(max = 500) String question
) {
}
