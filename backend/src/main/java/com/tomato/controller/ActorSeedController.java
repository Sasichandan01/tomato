package com.tomato.controller;

import com.tomato.dto.SeedActorsRequest;
import com.tomato.dto.SeedActorsResponse;
import com.tomato.security.JwtService;
import com.tomato.service.ActorSeedService;
import jakarta.validation.Valid;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "app.eval.actors-enabled", havingValue = "true")
public class ActorSeedController {

    private final ActorSeedService actorSeedService;
    private final JwtService jwtService;

    public ActorSeedController(ActorSeedService actorSeedService, JwtService jwtService) {
        this.actorSeedService = actorSeedService;
        this.jwtService = jwtService;
    }

    @PostMapping("/actors")
    public ResponseEntity<SeedActorsResponse> seedActors(@Valid @RequestBody SeedActorsRequest request) {
        SeedActorsResponse response = actorSeedService.seedActors(request);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok();
        selectCookieToken(response)
                .ifPresent(token -> builder.header(HttpHeaders.SET_COOKIE, jwtService.buildAuthCookie(token).toString()));
        return builder.body(response);
    }

    private Optional<String> selectCookieToken(SeedActorsResponse response) {
        if (response.customers() != null && !response.customers().isEmpty()) {
            return Optional.of(response.customers().get(0).token());
        }
        if (response.restaurants() != null && !response.restaurants().isEmpty()) {
            return Optional.of(response.restaurants().get(0).token());
        }
        if (response.riders() != null && !response.riders().isEmpty()) {
            return Optional.of(response.riders().get(0).token());
        }
        return Optional.empty();
    }
}
