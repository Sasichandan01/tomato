package com.tomato.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.dto.CreateOrderRequest;
import com.tomato.dto.CreateOrderResult;
import com.tomato.dto.OrderItemRequest;
import com.tomato.dto.OrderResponse;
import com.tomato.entity.Order;
import com.tomato.entity.OrderItem;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.Role;
import com.tomato.event.OrderReadyEvent;
import com.tomato.event.OrderTrackingChangedEvent;
import com.tomato.exception.ApiException;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import com.tomato.security.AuthenticatedUser;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OrderService {

    private static final BigDecimal MAX_ORDER_TOTAL = new BigDecimal("99999999.99");

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final OrderStateMachine orderStateMachine;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final TransactionOperations newTx;

    @Autowired
    public OrderService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            OrderStateMachine orderStateMachine,
            ApplicationEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager) {
        this(
                orderRepository,
                restaurantRepository,
                orderStateMachine,
                eventPublisher,
                objectMapper,
                requiresNewTemplate(transactionManager));
    }

    OrderService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            OrderStateMachine orderStateMachine,
            ApplicationEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            TransactionOperations newTx) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.orderStateMachine = orderStateMachine;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.newTx = newTx;
    }

    /**
     * Idempotent order creation keyed by {@code (customer_id, idempotency_key)}.
     * A deterministic SHA-256 hash of the canonical payload replays the original order on match
     * and returns {@code 422} if the same key is reused with a different body.
     */
    public CreateOrderResult createOrder(
            CreateOrderRequest request,
            String rawIdempotencyKey,
            AuthenticatedUser actor) {
        String idempotencyKey = rawIdempotencyKey == null ? "" : rawIdempotencyKey.trim();
        if (idempotencyKey.isEmpty() || idempotencyKey.length() > 255) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Idempotency-Key header must be 1 to 255 characters");
        }

        String requestHash = computeRequestHash(request);

        Optional<Order> existing = orderRepository.findByCustomerIdAndIdempotencyKeyWithItems(actor.id(), idempotencyKey);
        if (existing.isPresent()) {
            return resolveReplay(existing.get(), requestHash);
        }

        if (!restaurantRepository.existsById(request.restaurantId())) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Restaurant not found");
        }

        BigDecimal total = computeTotal(request.items());
        if (total.compareTo(MAX_ORDER_TOTAL) > 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Order total exceeds maximum allowed amount");
        }

        try {
            Order saved = newTx.execute(status -> {
                Order order = new Order(
                        UUID.randomUUID(),
                        actor.id(),
                        request.restaurantId(),
                        total,
                        request.deliveryLocation().lat(),
                        request.deliveryLocation().lng(),
                        idempotencyKey,
                        requestHash,
                        Instant.now());
                for (OrderItemRequest item : request.items()) {
                    order.addItem(new OrderItem(
                            UUID.randomUUID(),
                            item.name().trim(),
                            item.quantity(),
                            scaleMoney(item.unitPrice())));
                }
                return orderRepository.saveAndFlush(order);
            });
            return new CreateOrderResult(OrderResponse.from(saved), false);
        } catch (DataIntegrityViolationException ex) {
            // Re-read outside the aborted insert transaction to handle concurrent duplicate submits.
            Order winner = orderRepository
                    .findByCustomerIdAndIdempotencyKeyWithItems(actor.id(), idempotencyKey)
                    .orElseThrow(() -> ex);
            return resolveReplay(winner, requestHash);
        }
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(UUID orderId, AuthenticatedUser actor) {
        Order order = orderRepository.findByIdWithItems(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Order not found"));
        ensureCanView(order, actor);
        return OrderResponse.from(order);
    }

    @Transactional
    public OrderResponse updateOrderStatus(UUID orderId, OrderStatus targetStatus, AuthenticatedUser actor) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Order not found"));

        orderStateMachine.validateTransition(order, targetStatus, actor);
        Instant now = Instant.now();
        order.applyStatus(targetStatus, now);
        Order saved = orderRepository.save(order);

        eventPublisher.publishEvent(new OrderTrackingChangedEvent(
                saved.getId(),
                saved.getStatus(),
                saved.getPaymentStatus(),
                saved.getRiderId(),
                now));
        if (targetStatus == OrderStatus.READY) {
            eventPublisher.publishEvent(new OrderReadyEvent(saved.getId()));
        }
        return OrderResponse.from(saved);
    }

    private CreateOrderResult resolveReplay(Order existing, String requestHash) {
        if (!existing.getRequestHash().equals(requestHash)) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "Idempotency-Key was already used with a different request body");
        }
        return new CreateOrderResult(OrderResponse.from(existing), true);
    }

    private void ensureCanView(Order order, AuthenticatedUser actor) {
        if (actor.role() == Role.ADMIN) {
            return;
        }
        boolean isCustomer = actor.role() == Role.CUSTOMER && order.getCustomerId().equals(actor.id());
        boolean isRestaurant = actor.role() == Role.RESTAURANT && order.getRestaurantId().equals(actor.id());
        boolean isAssignedRider = actor.role() == Role.RIDER
                && order.getRiderId() != null
                && order.getRiderId().equals(actor.id());
        if (!isCustomer && !isRestaurant && !isAssignedRider) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Access denied for this order");
        }
    }

    private BigDecimal computeTotal(List<OrderItemRequest> items) {
        BigDecimal sum = BigDecimal.ZERO;
        for (OrderItemRequest item : items) {
            BigDecimal lineTotal = scaleMoney(item.unitPrice()).multiply(BigDecimal.valueOf(item.quantity()));
            sum = sum.add(lineTotal);
        }
        return scaleMoney(sum);
    }

    private BigDecimal scaleMoney(BigDecimal value) {
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }

    private String computeRequestHash(CreateOrderRequest request) {
        List<CanonicalItem> canonicalItems = request.items().stream()
                .map(item -> new CanonicalItem(
                        item.name().trim(),
                        item.quantity(),
                        scaleMoney(item.unitPrice()).toPlainString()))
                .sorted(Comparator
                        .comparing(CanonicalItem::name)
                        .thenComparingInt(CanonicalItem::quantity)
                        .thenComparing(CanonicalItem::unitPrice))
                .toList();
        CanonicalOrderPayload payload = new CanonicalOrderPayload(
                request.restaurantId().toString(),
                canonicalItems,
                BigDecimal.valueOf(request.deliveryLocation().lat()).stripTrailingZeros().toPlainString(),
                BigDecimal.valueOf(request.deliveryLocation().lng()).stripTrailingZeros().toPlainString());
        try {
            byte[] json = objectMapper.writeValueAsBytes(payload);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(json);
            return HexFormat.of().formatHex(digest);
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Failed to hash order request", ex);
        }
    }

    private static TransactionTemplate requiresNewTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    private record CanonicalOrderPayload(
            String restaurantId,
            List<CanonicalItem> items,
            String lat,
            String lng
    ) {
    }

    private record CanonicalItem(String name, int quantity, String unitPrice) {
    }
}
