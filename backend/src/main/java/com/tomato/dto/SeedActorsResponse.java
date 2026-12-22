package com.tomato.dto;

import java.util.List;

public record SeedActorsResponse(
        List<SeededRider> riders,
        List<SeededActor> restaurants,
        List<SeededActor> customers
) {
}
