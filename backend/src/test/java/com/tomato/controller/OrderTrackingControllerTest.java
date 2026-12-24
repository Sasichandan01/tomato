package com.tomato.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.config.SecurityConfig;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.exception.GlobalExceptionHandler;
import com.tomato.security.AuthenticatedUser;
import com.tomato.security.JwtAuthenticationFilter;
import com.tomato.security.JwtService;
import com.tomato.service.OrderTrackingService;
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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@WebMvcTest(controllers = OrderTrackingController.class)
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
class OrderTrackingControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private OrderTrackingService orderTrackingService;

    @Test
    void trackOrderRequiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/orders/" + UUID.randomUUID() + "/track")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void trackOrderReturnsJson403EvenWhenAcceptingEventStream() throws Exception {
        UUID orderId = UUID.randomUUID();
        String otherCustomerToken = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);
        when(orderTrackingService.subscribe(eq(orderId), any(AuthenticatedUser.class)))
                .thenThrow(new ApiException(HttpStatus.FORBIDDEN, "Access denied for this order"));

        mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .header("Authorization", "Bearer " + otherCustomerToken)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.message").value("Access denied for this order"));
    }

    @Test
    void trackOrderStartsSseStreamForAuthorizedUser() throws Exception {
        UUID orderId = UUID.randomUUID();
        String customerToken = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);
        SseEmitter emitter = new SseEmitter(5_000L);
        when(orderTrackingService.subscribe(eq(orderId), any(AuthenticatedUser.class))).thenReturn(emitter);

        mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .header("Authorization", "Bearer " + customerToken)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andExpect(status().isOk());

        emitter.complete();
    }
}
