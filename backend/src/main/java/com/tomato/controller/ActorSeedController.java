package com.tomato.controller;

import com.tomato.dto.SeedActorsRequest;
import com.tomato.dto.SeedActorsResponse;
import com.tomato.service.ActorSeedService;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "app.eval.actors-enabled", havingValue = "true")
public class ActorSeedController {

    private final ActorSeedService actorSeedService;

    public ActorSeedController(ActorSeedService actorSeedService) {
        this.actorSeedService = actorSeedService;
    }

    @PostMapping("/actors")
    public SeedActorsResponse seedActors(@Valid @RequestBody SeedActorsRequest request) {
        return actorSeedService.seedActors(request);
    }
}
