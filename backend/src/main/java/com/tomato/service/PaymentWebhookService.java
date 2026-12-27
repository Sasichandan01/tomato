package com.tomato.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.dto.PaymentWebhookData;
import com.tomato.dto.PaymentWebhookEvent;
import com.tomato.dto.PaymentWebhookResponse;
import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import com.tomato.event.OrderTrackingChangedEvent;
import com.tomato.exception.ApiException;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.PaymentEventRepository;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PaymentWebhookService {

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookService.class);
    static final String PAYMENT_SUCCEEDED_EVENT = "payment.succeeded";

    private final WebhookSignatureVerifier signatureVerifier;
    private final PaymentEventRepository paymentEventRepository;
    private final OrderRepository orderRepository;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionOperations newTx;

    @Autowired
    public PaymentWebhookService(
            WebhookSignatureVerifier signatureVerifier,
            PaymentEventRepository paymentEventRepository,
            OrderRepository orderRepository,
            ObjectMapper objectMapper,
            ApplicationEventPublisher eventPublisher,
            PlatformTransactionManager transactionManager) {
        this(
                signatureVerifier,
                paymentEventRepository,
                orderRepository,
                objectMapper,
                eventPublisher,
                requiresNewTemplate(transactionManager));
    }

    PaymentWebhookService(
            WebhookSignatureVerifier signatureVerifier,
            PaymentEventRepository paymentEventRepository,
            OrderRepository orderRepository,
            ObjectMapper objectMapper,
            TransactionOperations newTx) {
        this(signatureVerifier, paymentEventRepository, orderRepository, objectMapper, event -> {}, newTx);
    }

    PaymentWebhookService(
            WebhookSignatureVerifier signatureVerifier,
            PaymentEventRepository paymentEventRepository,
            OrderRepository orderRepository,
            ObjectMapper objectMapper,
            ApplicationEventPublisher eventPublisher,
            TransactionOperations newTx) {
        this.signatureVerifier = signatureVerifier;
        this.paymentEventRepository = paymentEventRepository;
        this.orderRepository = orderRepository;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
        this.newTx = newTx;
    }

    /**
     * Verifies the HMAC signature on raw bytes before parsing JSON. Runs the event insert and
     * order update in {@code REQUIRES_NEW} so duplicate deliveries roll back cleanly and return {@code 409}
     * with no side effects.
     */
    public PaymentWebhookResponse handleWebhook(String signatureHeader, byte[] rawBody) {
        signatureVerifier.verify(signatureHeader, rawBody);

        PaymentWebhookEvent event = parseEvent(rawBody);
        String eventId = requireText(event.id(), 255, "Event id is required and must be at most 255 characters");
        String eventType = requireText(event.type(), 64, "Event type is required and must be at most 64 characters");

        if (!PAYMENT_SUCCEEDED_EVENT.equals(eventType)) {
            return new PaymentWebhookResponse("ignored", eventId, null, null, null);
        }

        PaymentWebhookData data = event.data();
        if (data == null || data.orderId() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "data.order_id is required");
        }
        if (data.amount() == null || data.amount().compareTo(BigDecimal.ZERO) <= 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "data.amount must be greater than zero");
        }

        UUID orderId = data.orderId();
        BigDecimal amount = data.amount();

        try {
            return newTx.execute(status -> processPaymentSucceeded(eventId, eventType, orderId, amount));
        } catch (DataIntegrityViolationException ex) {
            // Re-check outside the aborted transaction to handle concurrent duplicate event deliveries.
            if (paymentEventRepository.existsById(eventId)) {
                throw new ApiException(HttpStatus.CONFLICT, "Duplicate payment event");
            }
            throw ex;
        }
    }

    private PaymentWebhookResponse processPaymentSucceeded(
            String eventId,
            String eventType,
            UUID orderId,
            BigDecimal amount) {
        if (paymentEventRepository.existsById(eventId)) {
            throw new ApiException(HttpStatus.CONFLICT, "Duplicate payment event");
        }

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Order not found"));

        if (order.getPaymentStatus() == PaymentStatus.PAID) {
            throw new ApiException(HttpStatus.CONFLICT, "Order is already paid");
        }

        if (amount.compareTo(order.getTotal()) != 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Payment amount does not match order total");
        }

        BigDecimal storedAmount = amount.setScale(2, RoundingMode.UNNECESSARY);
        Instant now = Instant.now();
        // Atomic INSERT ... ON CONFLICT DO NOTHING avoids Spring Data save()/merge() turning duplicates into UPDATEs.
        int inserted = paymentEventRepository.insertIfAbsent(eventId, orderId, eventType, storedAmount, now);
        if (inserted == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "Duplicate payment event");
        }

        boolean wasCancelled = order.getStatus() == OrderStatus.CANCELLED;
        order.markPaid();
        if (order.getStatus() == OrderStatus.PLACED) {
            order.applyStatus(OrderStatus.ACCEPTED, now);
        } else if (wasCancelled) {
            log.warn("Late payment succeeded for CANCELLED order {} (event {}); refund required", orderId, eventId);
        }
        orderRepository.save(order);
        eventPublisher.publishEvent(new OrderTrackingChangedEvent(
                order.getId(),
                order.getStatus(),
                order.getPaymentStatus(),
                order.getRiderId(),
                now));

        return new PaymentWebhookResponse(
                wasCancelled ? "processed_cancelled_refund_needed" : "processed",
                eventId,
                order.getId(),
                order.getStatus(),
                order.getPaymentStatus());
    }

    private PaymentWebhookEvent parseEvent(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Malformed JSON request body");
        }
        try {
            PaymentWebhookEvent event = objectMapper.readValue(rawBody, PaymentWebhookEvent.class);
            if (event == null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "Malformed JSON request body");
            }
            return event;
        } catch (IOException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Malformed JSON request body");
        }
    }

    private String requireText(String value, int maxLength, String errorMessage) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty() || trimmed.length() > maxLength) {
            throw new ApiException(HttpStatus.BAD_REQUEST, errorMessage);
        }
        return trimmed;
    }

    private static TransactionTemplate requiresNewTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }
}

