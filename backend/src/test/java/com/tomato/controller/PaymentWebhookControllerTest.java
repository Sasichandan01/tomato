package com.tomato.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.config.SecurityConfig;
import com.tomato.entity.Order;
import com.tomato.exception.GlobalExceptionHandler;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.PaymentEventRepository;
import com.tomato.security.JwtAuthenticationFilter;
import com.tomato.security.JwtService;
import com.tomato.service.PaymentWebhookService;
import com.tomato.service.WebhookSignatureVerifier;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;

@WebMvcTest(controllers = PaymentWebhookController.class)
@Import({
    SecurityConfig.class,
    JwtAuthenticationFilter.class,
    JwtService.class,
    GlobalExceptionHandler.class,
    WebhookSignatureVerifier.class,
    PaymentWebhookService.class
})
@TestPropertySource(properties = {
    "app.jwt.secret=this-is-a-test-secret-key-at-least-32-bytes",
    "app.jwt.expiration-minutes=60",
    "app.payment.webhook-secret=mvc-test-webhook-secret",
    "app.payment.webhook-tolerance-seconds=300"
})
class PaymentWebhookControllerTest {

    private static final String WEBHOOK_SECRET = "mvc-test-webhook-secret";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PaymentEventRepository paymentEventRepository;

    @MockitoBean
    private OrderRepository orderRepository;

    @MockitoBean
    private PlatformTransactionManager transactionManager;

    private String sign(long timestampSeconds, byte[] rawBody) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestampSeconds + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(rawBody);
        return "t=" + timestampSeconds + ",v1=" + HexFormat.of().formatHex(mac.doFinal());
    }

    @Test
    void validWebhookWithCustomWhitespaceAndKeyOrderVerifiesRawBodyAndReturns200() throws Exception {
        UUID orderId = UUID.randomUUID();
        Order order = new Order(
                orderId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                new BigDecimal("240.00"),
                12.9716,
                77.5946,
                "idem-mvc",
                "a".repeat(64),
                Instant.now());

        when(paymentEventRepository.existsById("evt_mvc_1")).thenReturn(false);
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(paymentEventRepository.insertIfAbsent(
                eq("evt_mvc_1"), eq(orderId), eq("payment.succeeded"), eq(new BigDecimal("240.00")), any(Instant.class)))
                .thenReturn(1);
        when(orderRepository.save(order)).thenReturn(order);

        String rawJson = "{  \"data\" : { \"amount\": 240.00, \"order_id\": \"" + orderId
                + "\" }, \"type\": \"payment.succeeded\",  \"id\" : \"evt_mvc_1\" }\n";
        byte[] rawBytes = rawJson.getBytes(StandardCharsets.UTF_8);
        String sig = sign(Instant.now().getEpochSecond(), rawBytes);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBytes))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"))
                .andExpect(jsonPath("$.eventId").value("evt_mvc_1"))
                .andExpect(jsonPath("$.orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.orderStatus").value("ACCEPTED"))
                .andExpect(jsonPath("$.paymentStatus").value("PAID"));
    }

    @Test
    void missingSignatureHeaderReturns401() throws Exception {
        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"evt_1\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void invalidOrStaleSignatureReturns401() throws Exception {
        byte[] rawBytes = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\"}".getBytes(StandardCharsets.UTF_8);
        long staleTimestamp = Instant.now().getEpochSecond() - 600;

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(staleTimestamp, rawBytes))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBytes))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + Instant.now().getEpochSecond() + ",v1=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBytes))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void duplicateEventIdReturns409() throws Exception {
        UUID orderId = UUID.randomUUID();
        when(paymentEventRepository.existsById("evt_dup_mvc")).thenReturn(true);

        String rawJson = "{\"id\":\"evt_dup_mvc\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + orderId + "\",\"amount\":240.00}}";
        byte[] rawBytes = rawJson.getBytes(StandardCharsets.UTF_8);
        String sig = sign(Instant.now().getEpochSecond(), rawBytes);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBytes))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
    }
}

