package com.tomato.controller;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RootController {

    @GetMapping("/")
    public ResponseEntity<Map<String, Object>> root() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service", "Tomato Live API");
        body.put("status", "UP");
        body.put("docs", "/docs");
        body.put("openapi", "/openapi.yaml");
        body.put("health", "/health");
        body.put("auth", Map.of(
                "register", "POST /auth/register",
                "login", "POST /auth/login (sets HttpOnly access_token cookie)",
                "seedEvalActors", "POST /api/eval/actors (when enabled, returns Bearer JWTs)",
                "usage", "Pass Authorization: Bearer <token> or the access_token cookie on protected endpoints"));
        return ResponseEntity.ok(body);
    }
}
