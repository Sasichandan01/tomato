package com.tomato.controller;

import com.tomato.dto.SupportAskRequest;
import com.tomato.dto.SupportAskResponse;
import com.tomato.security.AuthenticatedUser;
import com.tomato.service.SupportService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    public SupportAskResponse ask(
            @Valid @RequestBody SupportAskRequest request,
            @AuthenticationPrincipal AuthenticatedUser currentUser) {
        return supportService.ask(request.orderId(), request.question(), currentUser);
    }
}
