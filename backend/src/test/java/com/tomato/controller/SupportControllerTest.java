package com.tomato.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.config.SecurityConfig;
import com.tomato.dto.SupportAskResponse;
import com.tomato.dto.SupportDelayClassification;
import com.tomato.dto.SupportFactsBundle;
import com.tomato.dto.SupportOrderFacts;
import com.tomato.dto.SupportTrackingFacts;
import com.tomato.entity.DelayReason;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.exception.GlobalExceptionHandler;
import com.tomato.security.AuthenticatedUser;
import com.tomato.security.JwtAuthenticationFilter;
import com.tomato.security.JwtService;
import com.tomato.service.SupportService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = SupportController.class)
@Import({
    SecurityConfig.class,
    JwtAuthenticationFilter.class,
    JwtService.class,
    GlobalExceptionHandler.class
})
@TestPropertySource(properties = {
    "app.jwt.secret=this-is-a-test-secret-key-at-least-32-bytes",
    "app.jwt.expiration-minutes=60"
})
class SupportControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private SupportService supportService;

    @Test
    void askRequiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/support/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + UUID.randomUUID() + "\",\"question\":\"Where is my order?\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void askValidatesRequestBody() throws Exception {
        String token = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void askReturns403ForNonOwner() throws Exception {
        UUID orderId = UUID.randomUUID();
        String token = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);
        when(supportService.ask(eq(orderId), eq("Where is my order?"), any(AuthenticatedUser.class)))
                .thenThrow(new ApiException(HttpStatus.FORBIDDEN, "Access denied for this order"));

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.message").value("Access denied for this order"));
    }

    @Test
    void askReturnsSupportResponseWithSnakeCaseFields() throws Exception {
        UUID orderId = UUID.randomUUID();
        String token = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);

        SupportOrderFacts orderFacts = new SupportOrderFacts(
                orderId, OrderStatus.PICKED_UP, PaymentStatus.PAID, UUID.randomUUID(), "Spice Garden",
                true, Instant.parse("2026-12-24T11:40:00Z"), Instant.parse("2026-12-24T11:42:00Z"),
                Instant.parse("2026-12-24T11:50:00Z"), Instant.parse("2026-12-24T11:54:00Z"),
                null, null, false, 0);
        SupportTrackingFacts trackingFacts = new SupportTrackingFacts(
                true, 12.98, 77.60, true, Instant.parse("2026-12-24T11:59:55Z"), 1.2, 180, 3.0);
        SupportDelayClassification delay = new SupportDelayClassification(
                DelayReason.ON_TIME, "Rider has picked up your order and is on the way.");
        SupportAskResponse response = new SupportAskResponse(
                orderId,
                "Your order is on the way with ETA 3.0 minutes.",
                OrderStatus.PICKED_UP,
                DelayReason.ON_TIME,
                delay.summary(),
                3.0,
                "fallback",
                new SupportFactsBundle(orderFacts, trackingFacts, delay));

        when(supportService.ask(eq(orderId), eq("Where is my order?"), any(AuthenticatedUser.class)))
                .thenReturn(response);

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PICKED_UP"))
                .andExpect(jsonPath("$.delay_reason").value("ON_TIME"))
                .andExpect(jsonPath("$.eta_minutes").value(3.0))
                .andExpect(jsonPath("$.source").value("fallback"))
                .andExpect(jsonPath("$.facts.order.restaurant_name").value("Spice Garden"))
                .andExpect(jsonPath("$.facts.tracking.rider_online").value(true));
    }
}
