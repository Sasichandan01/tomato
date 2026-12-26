package com.tomato.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.config.SecurityConfig;
import com.tomato.dto.Coordinates;
import com.tomato.dto.CreateOrderRequest;
import com.tomato.dto.CreateOrderResult;
import com.tomato.dto.OrderItemResponse;
import com.tomato.dto.OrderResponse;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.exception.GlobalExceptionHandler;
import com.tomato.security.AuthenticatedUser;
import com.tomato.security.JwtAuthenticationFilter;
import com.tomato.security.JwtService;
import com.tomato.service.OrderService;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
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

@WebMvcTest(controllers = OrderController.class)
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
class OrderControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private OrderService orderService;

    private String validOrderJson(UUID restaurantId) {
        return """
                {
                  "restaurantId": "%s",
                  "items": [{"name": "Masala Dosa", "quantity": 2, "unitPrice": 120.00}],
                  "deliveryLocation": {"lat": 12.9716, "lng": 77.5946}
                }
                """.formatted(restaurantId);
    }

    private OrderResponse sampleOrderResponse(UUID orderId, UUID customerId, UUID restaurantId, OrderStatus status) {
        return new OrderResponse(
                orderId,
                customerId,
                restaurantId,
                null,
                null,
                status,
                PaymentStatus.UNPAID,
                new BigDecimal("240.00"),
                new Coordinates(12.9716, 77.5946),
                List.of(new OrderItemResponse("Masala Dosa", 2, new BigDecimal("120.00"))),
                Instant.now(),
                null,
                null,
                null,
                null,
                null);
    }

    @Test
    void createOrderRequiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "k-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validOrderJson(UUID.randomUUID())))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void createOrderRejectsNonCustomerRole() throws Exception {
        String restaurantToken = jwtService.generateToken(UUID.randomUUID(), Role.RESTAURANT);

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .header("Idempotency-Key", "k-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validOrderJson(UUID.randomUUID())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
    }

    @Test
    void createOrderRequiresIdempotencyKeyHeader() throws Exception {
        String customerToken = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validOrderJson(UUID.randomUUID())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Missing required header: Idempotency-Key"));
    }

    @Test
    void createOrderRejectsBlankIdempotencyKeyHeader() throws Exception {
        String customerToken = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "   ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validOrderJson(UUID.randomUUID())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void createOrderReturns201WithIdStatusAndTotal() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        String customerToken = jwtService.generateToken(customerId, Role.CUSTOMER);

        OrderResponse response = sampleOrderResponse(orderId, customerId, restaurantId, OrderStatus.PLACED);
        when(orderService.createOrder(any(CreateOrderRequest.class), eq("k-create"), any(AuthenticatedUser.class)))
                .thenReturn(new CreateOrderResult(response, false));

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "k-create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validOrderJson(restaurantId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(240.00));
    }

    @Test
    void duplicateIdempotentCreateReturns200WithSameOrder() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        String customerToken = jwtService.generateToken(customerId, Role.CUSTOMER);

        OrderResponse response = sampleOrderResponse(orderId, customerId, restaurantId, OrderStatus.PLACED);
        when(orderService.createOrder(any(CreateOrderRequest.class), eq("k-replay"), any(AuthenticatedUser.class)))
                .thenReturn(new CreateOrderResult(response, true));

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "k-replay")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validOrderJson(restaurantId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(240.00));
    }

    @Test
    void createOrderWithConflictingPayloadReturns422() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        String customerToken = jwtService.generateToken(customerId, Role.CUSTOMER);

        when(orderService.createOrder(any(CreateOrderRequest.class), eq("k-conflict"), any(AuthenticatedUser.class)))
                .thenThrow(new ApiException(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "Idempotency-Key was already used with a different request body"));

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "k-conflict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validOrderJson(restaurantId)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));
    }

    @Test
    void createOrderValidationErrorReturns400WithFieldErrors() throws Exception {
        String customerToken = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);
        String badBody = """
                {
                  "restaurantId": "%s",
                  "items": [],
                  "deliveryLocation": {"lat": 120.0, "lng": 77.5946}
                }
                """.formatted(UUID.randomUUID());

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "k-bad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.fieldErrors.items").exists())
                .andExpect(jsonPath("$.fieldErrors['deliveryLocation.lat']").exists());
    }

    @Test
    void getOrderReturnsOrderJson() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        String token = jwtService.generateToken(customerId, Role.CUSTOMER);

        when(orderService.getOrder(eq(orderId), any(AuthenticatedUser.class)))
                .thenReturn(sampleOrderResponse(orderId, customerId, restaurantId, OrderStatus.PLACED));

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(240.00));
    }

    @Test
    void updateOrderStatusPropagates409Conflict() throws Exception {
        UUID orderId = UUID.randomUUID();
        String token = jwtService.generateToken(UUID.randomUUID(), Role.RESTAURANT);

        when(orderService.updateOrderStatus(eq(orderId), eq(OrderStatus.ACCEPTED), any(AuthenticatedUser.class)))
                .thenThrow(new ApiException(HttpStatus.CONFLICT, "Order cannot be accepted before payment"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status": "ACCEPTED"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("Order cannot be accepted before payment"));
    }

    @Test
    void getOrderAuthenticatesUsingCookieWithoutAuthorizationHeader() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        String token = jwtService.generateToken(customerId, Role.CUSTOMER);

        when(orderService.getOrder(eq(orderId), any(AuthenticatedUser.class)))
                .thenReturn(sampleOrderResponse(orderId, customerId, restaurantId, OrderStatus.PLACED));

        mockMvc.perform(get("/api/orders/" + orderId)
                        .cookie(new Cookie("access_token", token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PLACED"));
    }
}
