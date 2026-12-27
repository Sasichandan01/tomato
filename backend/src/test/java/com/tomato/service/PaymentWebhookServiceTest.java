package com.tomato.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.dto.PaymentWebhookResponse;
import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import com.tomato.exception.ApiException;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.PaymentEventRepository;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionOperations;

class PaymentWebhookServiceTest {

    private static final String SECRET = "service-test-secret";
    private static final long NOW_SECONDS = 1_766_460_000L;

    private PaymentEventRepository paymentEventRepository;
    private OrderRepository orderRepository;
    private PaymentWebhookService service;

    @BeforeEach
    void setUp() {
        Clock fixedClock = Clock.fixed(Instant.ofEpochSecond(NOW_SECONDS), ZoneOffset.UTC);
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(SECRET, 300, fixedClock);
        paymentEventRepository = mock(PaymentEventRepository.class);
        orderRepository = mock(OrderRepository.class);
        service = new PaymentWebhookService(
                verifier,
                paymentEventRepository,
                orderRepository,
                new ObjectMapper(),
                TransactionOperations.withoutTransaction());
    }

    private String sign(byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((NOW_SECONDS + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(body);
        return "t=" + NOW_SECONDS + ",v1=" + HexFormat.of().formatHex(mac.doFinal());
    }

    private Order newOrder(UUID orderId, BigDecimal total) {
        return new Order(
                orderId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                total,
                12.9716,
                77.5946,
                "idem-" + orderId,
                "a".repeat(64),
                Instant.ofEpochSecond(NOW_SECONDS - 60));
    }

    private byte[] payload(String eventId, String type, UUID orderId, String amount) {
        String json = """
                {"id":"%s","type":"%s","data":{"order_id":"%s","amount":%s}}
                """.formatted(eventId, type, orderId, amount);
        return json.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void validPaymentMarksOrderPaidAndTransitionsPlacedToAccepted() throws Exception {
        UUID orderId = UUID.randomUUID();
        Order order = newOrder(orderId, new BigDecimal("240.00"));
        when(paymentEventRepository.existsById("evt_1")).thenReturn(false);
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(paymentEventRepository.insertIfAbsent(
                eq("evt_1"), eq(orderId), eq("payment.succeeded"), eq(new BigDecimal("240.00")), any(Instant.class)))
                .thenReturn(1);
        when(orderRepository.save(order)).thenReturn(order);

        byte[] body = payload("evt_1", "payment.succeeded", orderId, "240");
        PaymentWebhookResponse response = service.handleWebhook(sign(body), body);

        assertEquals("processed", response.status());
        assertEquals("evt_1", response.eventId());
        assertEquals(orderId, response.orderId());
        assertEquals(OrderStatus.ACCEPTED, response.orderStatus());
        assertEquals(PaymentStatus.PAID, response.paymentStatus());
        assertNotNull(order.getAcceptedAt());

        ArgumentCaptor<BigDecimal> amountCaptor = ArgumentCaptor.forClass(BigDecimal.class);
        verify(paymentEventRepository).insertIfAbsent(
                eq("evt_1"), eq(orderId), eq("payment.succeeded"), amountCaptor.capture(), any(Instant.class));
        assertEquals(new BigDecimal("240.00"), amountCaptor.getValue());
    }

    @Test
    void duplicateEventIdReturns409WithNoSideEffects() throws Exception {
        UUID orderId = UUID.randomUUID();
        when(paymentEventRepository.existsById("evt_dup")).thenReturn(true);

        byte[] body = payload("evt_dup", "payment.succeeded", orderId, "240.00");
        ApiException ex = assertThrows(ApiException.class, () -> service.handleWebhook(sign(body), body));

        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        verify(orderRepository, never()).findByIdForUpdate(any());
        verify(orderRepository, never()).save(any());
        verify(paymentEventRepository, never()).insertIfAbsent(any(), any(), any(), any(), any());
    }

    @Test
    void differentEventIdForAlreadyPaidOrderReturns409WithNoSideEffects() throws Exception {
        UUID orderId = UUID.randomUUID();
        Order order = newOrder(orderId, new BigDecimal("240.00"));
        order.markPaid();
        when(paymentEventRepository.existsById("evt_new")).thenReturn(false);
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));

        byte[] body = payload("evt_new", "payment.succeeded", orderId, "240.00");
        ApiException ex = assertThrows(ApiException.class, () -> service.handleWebhook(sign(body), body));

        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        verify(paymentEventRepository, never()).insertIfAbsent(any(), any(), any(), any(), any());
        verify(orderRepository, never()).save(any());
    }

    @Test
    void concurrentDuplicateInsertReturns409() throws Exception {
        UUID orderId = UUID.randomUUID();
        Order order = newOrder(orderId, new BigDecimal("150.00"));
        when(paymentEventRepository.existsById("evt_race")).thenReturn(false);
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(paymentEventRepository.insertIfAbsent(
                eq("evt_race"), eq(orderId), eq("payment.succeeded"), eq(new BigDecimal("150.00")), any(Instant.class)))
                .thenReturn(0);

        byte[] body = payload("evt_race", "payment.succeeded", orderId, "150.00");
        ApiException ex = assertThrows(ApiException.class, () -> service.handleWebhook(sign(body), body));

        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        verify(orderRepository, never()).save(any());
    }

    @Test
    void amountMismatchReturns400AndDoesNotRecordEventOrMutateOrder() throws Exception {
        UUID orderId = UUID.randomUUID();
        Order order = newOrder(orderId, new BigDecimal("240.00"));
        when(paymentEventRepository.existsById("evt_bad_amt")).thenReturn(false);
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));

        byte[] body = payload("evt_bad_amt", "payment.succeeded", orderId, "239.99");
        ApiException ex = assertThrows(ApiException.class, () -> service.handleWebhook(sign(body), body));

        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
        assertEquals(PaymentStatus.UNPAID, order.getPaymentStatus());
        assertEquals(OrderStatus.PLACED, order.getStatus());
        verify(paymentEventRepository, never()).insertIfAbsent(any(), any(), any(), any(), any());
        verify(orderRepository, never()).save(any());
    }

    @Test
    void missingOrderReturns404AndDoesNotRecordEvent() throws Exception {
        UUID orderId = UUID.randomUUID();
        when(paymentEventRepository.existsById("evt_404")).thenReturn(false);
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.empty());

        byte[] body = payload("evt_404", "payment.succeeded", orderId, "100.00");
        ApiException ex = assertThrows(ApiException.class, () -> service.handleWebhook(sign(body), body));

        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
        verify(paymentEventRepository, never()).insertIfAbsent(any(), any(), any(), any(), any());
    }

    @Test
    void cancelledOrderRecordsEventAndMarksPaidWithoutChangingStatus() throws Exception {
        UUID orderId = UUID.randomUUID();
        Order order = newOrder(orderId, new BigDecimal("180.00"));
        order.applyStatus(OrderStatus.CANCELLED, Instant.ofEpochSecond(NOW_SECONDS - 10));
        when(paymentEventRepository.existsById("evt_cancel")).thenReturn(false);
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(paymentEventRepository.insertIfAbsent(
                eq("evt_cancel"), eq(orderId), eq("payment.succeeded"), eq(new BigDecimal("180.00")), any(Instant.class)))
                .thenReturn(1);
        when(orderRepository.save(order)).thenReturn(order);

        byte[] body = payload("evt_cancel", "payment.succeeded", orderId, "180.00");
        PaymentWebhookResponse response = service.handleWebhook(sign(body), body);

        assertEquals("processed_cancelled_refund_needed", response.status());
        assertEquals(OrderStatus.CANCELLED, response.orderStatus());
        assertEquals(PaymentStatus.PAID, response.paymentStatus());
        assertNull(order.getAcceptedAt());
        verify(paymentEventRepository).insertIfAbsent(
                eq("evt_cancel"), eq(orderId), eq("payment.succeeded"), eq(new BigDecimal("180.00")), any(Instant.class));
    }

    @Test
    void unsupportedEventTypeIsIgnoredCleanly() throws Exception {
        byte[] body = "{\"id\":\"evt_other\",\"type\":\"payment.refunded\",\"data\":{}}"
                .getBytes(StandardCharsets.UTF_8);

        PaymentWebhookResponse response = service.handleWebhook(sign(body), body);

        assertEquals("ignored", response.status());
        assertEquals("evt_other", response.eventId());
        assertNull(response.orderId());
        verify(paymentEventRepository, never()).insertIfAbsent(any(), any(), any(), any(), any());
        verify(orderRepository, never()).findByIdForUpdate(any());
    }

    @Test
    void malformedJsonReturns400() throws Exception {
        byte[] body = "{not-json".getBytes(StandardCharsets.UTF_8);

        ApiException ex = assertThrows(ApiException.class, () -> service.handleWebhook(sign(body), body));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }
}

