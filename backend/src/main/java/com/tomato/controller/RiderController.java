package com.tomato.controller;

import com.tomato.dto.AcceptOfferResponse;
import com.tomato.dto.RiderLocationRequest;
import com.tomato.dto.RiderLocationResponse;
import com.tomato.dto.RiderOffersResponse;
import com.tomato.security.AuthenticatedUser;
import com.tomato.service.OfferService;
import com.tomato.service.RiderLocationService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
public class RiderController {

    private final RiderLocationService riderLocationService;
    private final OfferService offerService;

    public RiderController(RiderLocationService riderLocationService, OfferService offerService) {
        this.riderLocationService = riderLocationService;
        this.offerService = offerService;
    }

    @PostMapping("/{id}/location")
    public RiderLocationResponse updateLocation(
            @PathVariable UUID id,
            @Valid @RequestBody RiderLocationRequest request,
            @AuthenticationPrincipal AuthenticatedUser currentUser) {
        return riderLocationService.updateLocation(id, request.lat(), request.lng(), currentUser);
    }

    @GetMapping("/{id}/offers")
    public RiderOffersResponse getOffers(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedUser currentUser) {
        return offerService.getPendingOffers(id, currentUser);
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    public AcceptOfferResponse acceptOffer(
            @PathVariable UUID id,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal AuthenticatedUser currentUser) {
        return offerService.acceptOffer(id, offerId, currentUser);
    }
}
