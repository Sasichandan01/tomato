package com.tomato.controller;

import com.tomato.dto.SurgeStatusResponse;
import com.tomato.service.SurgeEvaluator;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/dispatch")
@Validated
public class DispatchController {

    private final SurgeEvaluator surgeEvaluator;

    public DispatchController(SurgeEvaluator surgeEvaluator) {
        this.surgeEvaluator = surgeEvaluator;
    }

    @GetMapping("/surge")
    @PreAuthorize("hasRole('ADMIN')")
    public SurgeStatusResponse getSurgeStatus(
            @RequestParam @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90") double lat,
            @RequestParam @DecimalMin(value = "-180.0", message = "lng must be >= -180")
            @DecimalMax(value = "180.0", message = "lng must be <= 180") double lng) {
        return surgeEvaluator.evaluate(lat, lng);
    }
}
