package com.tomato.dto;

import java.util.UUID;

public record SeededRider(UUID id, String token, int capacity) {
}
