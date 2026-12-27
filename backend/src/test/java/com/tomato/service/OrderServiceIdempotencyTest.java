package com.tomato.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.dto.Coordinates;
import com.tomato.dto.CreateOrderRequest;
import com.tomato.dto.CreateOrderResult;
import com.tomato.dto.OrderItemRequest;
import com.tomato.dto.OrderResponse;
import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import com.tomato.entity.Role;
import com.tomato.event.OrderReadyEvent;
import com.tomato.event.OrderTrackingChangedEvent;
import com.tomato.exception.ApiException;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import com.tomato.security.AuthenticatedUser;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionOperations;

class OrderServiceIdempotencyTest {

    private OrderRepository orderRepository;
    private RestaurantRepository restaurantRepository;
    private ApplicationEventPublisher eventPublisher;
    private OrderService orderService;
    private AuthenticatedUser customer;
    private UUID restaurantId;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        restaurantRepository = mock(RestaurantRepository.class);
        eventPublisher = mock(ApplicationEventPublisher.class);
        orderService = new OrderService(
                orderRepository,
                restaurantRepository,
                new OrderStateMachine(),
                eventPublisher,
                new ObjectMapper(),
                TransactionOperations.withoutTransaction());
        customer = new AuthenticatedUser(UUID.randomUUID(), Role.CUSTOMER);
        restaurantId = UUID.randomUUID();
    }

    @Test
    void createOrderComputesTotalServerSideAndReturnsCreated() {
        when(orderRepository.findByCustomerIdAndIdempotencyKeyWithItems(customer.id(), "idem-1"))
                .thenReturn(Optional.empty());
        when(restaurantRepository.existsById(restaurantId)).thenReturn(true);
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(inv -> inv.getArgument(0));

        CreateOrderRequest request = new CreateOrderRequest(
                restaurantId,
                List.of(
                        new OrderItemRequest("Dosa", 2, new BigDecimal("80.50")),
                        new OrderItemRequest("Filter Coffee", 1, new BigDecimal("40.00"))),
                new Coordinates(12.9716, 77.5946));

        CreateOrderResult result = orderService.createOrder(request, "idem-1", customer);

        assertFalse(result.replayed());
        assertEquals(OrderStatus.PLACED, result.order().status());
        assertEquals(PaymentStatus.UNPAID, result.order().paymentStatus());
        assertEquals(new BigDecimal("201.00"), result.order().total());
        assertEquals(2, result.order().items().size());
    }

    @Test
    void sameKeyAndSameBodyReplaysOriginalOrderEvenWithDifferentNumericScale() {
        AtomicReference<Order> stored = new AtomicReference<>();
        when(orderRepository.findByCustomerIdAndIdempotencyKeyWithItems(customer.id(), "idem-2"))
                .thenAnswer(inv -> Optional.ofNullable(stored.get()));
        when(restaurantRepository.existsById(restaurantId)).thenReturn(true);
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(inv -> {
            Order order = inv.getArgument(0);
            stored.set(order);
            return order;
        });

        CreateOrderRequest first = new CreateOrderRequest(
                restaurantId,
                List.of(new OrderItemRequest("Idli", 2, new BigDecimal("50.0"))),
                new Coordinates(12.9716, 77.5946));
        CreateOrderRequest retry = new CreateOrderRequest(
                restaurantId,
                List.of(new OrderItemRequest("Idli", 2, new BigDecimal("50.00"))),
                new Coordinates(12.9716, 77.59460));

        CreateOrderResult firstResult = orderService.createOrder(first, "idem-2", customer);
        CreateOrderResult retryResult = orderService.createOrder(retry, "idem-2", customer);

        assertFalse(firstResult.replayed());
        assertTrue(retryResult.replayed());
        assertEquals(firstResult.order().id(), retryResult.order().id());
        assertEquals(firstResult.order().total(), retryResult.order().total());
    }

    @Test
    void sameKeyWithReorderedItemsReplaysOriginalOrder() {
        AtomicReference<Order> stored = new AtomicReference<>();
        when(orderRepository.findByCustomerIdAndIdempotencyKeyWithItems(customer.id(), "idem-reorder"))
                .thenAnswer(inv -> Optional.ofNullable(stored.get()));
        when(restaurantRepository.existsById(restaurantId)).thenReturn(true);
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(inv -> {
            Order order = inv.getArgument(0);
            stored.set(order);
            return order;
        });

        CreateOrderRequest first = new CreateOrderRequest(
                restaurantId,
                List.of(
                        new OrderItemRequest("Dosa", 2, new BigDecimal("80.00")),
                        new OrderItemRequest("Idli", 1, new BigDecimal("40.00"))),
                new Coordinates(12.9716, 77.5946));
        CreateOrderRequest reordered = new CreateOrderRequest(
                restaurantId,
                List.of(
                        new OrderItemRequest("Idli", 1, new BigDecimal("40.00")),
                        new OrderItemRequest("Dosa", 2, new BigDecimal("80.00"))),
                new Coordinates(12.9716, 77.5946));

        CreateOrderResult firstResult = orderService.createOrder(first, "idem-reorder", customer);
        CreateOrderResult retryResult = orderService.createOrder(reordered, "idem-reorder", customer);

        assertFalse(firstResult.replayed());
        assertTrue(retryResult.replayed());
        assertEquals(firstResult.order().id(), retryResult.order().id());
    }

    @Test
    void sameKeyAndDifferentBodyReturns422() {
        AtomicReference<Order> stored = new AtomicReference<>();
        when(orderRepository.findByCustomerIdAndIdempotencyKeyWithItems(customer.id(), "idem-3"))
                .thenAnswer(inv -> Optional.ofNullable(stored.get()));
        when(restaurantRepository.existsById(restaurantId)).thenReturn(true);
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(inv -> {
            Order order = inv.getArgument(0);
            stored.set(order);
            return order;
        });

        CreateOrderRequest first = new CreateOrderRequest(
                restaurantId,
                List.of(new OrderItemRequest("Biryani", 1, new BigDecimal("250.00"))),
                new Coordinates(12.9716, 77.5946));
        CreateOrderRequest different = new CreateOrderRequest(
                restaurantId,
                List.of(new OrderItemRequest("Biryani", 2, new BigDecimal("250.00"))),
                new Coordinates(12.9716, 77.5946));

        orderService.createOrder(first, "idem-3", customer);

        ApiException ex = assertThrows(
                ApiException.class,
                () -> orderService.createOrder(different, "idem-3", customer));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
    }

    @Test
    void concurrentDuplicateInsertReReadsWinnerAndReplaysOnMatchingHash() {
        AtomicReference<Order> storedByOtherThread = new AtomicReference<>();
        when(orderRepository.findByCustomerIdAndIdempotencyKeyWithItems(customer.id(), "idem-race"))
                .thenReturn(Optional.empty())
                .thenAnswer(inv -> Optional.ofNullable(storedByOtherThread.get()));
        when(restaurantRepository.existsById(restaurantId)).thenReturn(true);

        CreateOrderRequest request = new CreateOrderRequest(
                restaurantId,
                List.of(new OrderItemRequest("Pizza", 1, new BigDecimal("300.00"))),
                new Coordinates(12.9716, 77.5946));

        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(inv -> {
            Order attempt = inv.getArgument(0);
            // Simulate another thread committing the same key with the same payload first.
            Order winner = new Order(
                    UUID.randomUUID(),
                    customer.id(),
                    restaurantId,
                    new BigDecimal("300.00"),
                    12.9716,
                    77.5946,
                    "idem-race",
                    attempt.getRequestHash(),
                    Instant.now());
            storedByOtherThread.set(winner);
            throw new DataIntegrityViolationException("duplicate key value violates unique constraint");
        });

        CreateOrderResult result = orderService.createOrder(request, "idem-race", customer);

        assertTrue(result.replayed());
        assertEquals(storedByOtherThread.get().getId(), result.order().id());
    }

    @Test
    void concurrentDuplicateInsertWithDifferentHashReturns422() {
        Order winner = new Order(
                UUID.randomUUID(),
                customer.id(),
                restaurantId,
                new BigDecimal("100.00"),
                12.9716,
                77.5946,
                "idem-race-diff",
                "f".repeat(64),
                Instant.now());
        when(orderRepository.findByCustomerIdAndIdempotencyKeyWithItems(customer.id(), "idem-race-diff"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(winner));
        when(restaurantRepository.existsById(restaurantId)).thenReturn(true);
        when(orderRepository.saveAndFlush(any(Order.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate key"));

        CreateOrderRequest request = new CreateOrderRequest(
                restaurantId,
                List.of(new OrderItemRequest("Burger", 1, new BigDecimal("150.00"))),
                new Coordinates(12.9716, 77.5946));

        ApiException ex = assertThrows(
                ApiException.class,
                () -> orderService.createOrder(request, "idem-race-diff", customer));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
    }

    @Test
    void missingRestaurantReturns404() {
        when(orderRepository.findByCustomerIdAndIdempotencyKeyWithItems(customer.id(), "idem-404"))
                .thenReturn(Optional.empty());
        when(restaurantRepository.existsById(restaurantId)).thenReturn(false);

        CreateOrderRequest request = new CreateOrderRequest(
                restaurantId,
                List.of(new OrderItemRequest("Tea", 1, new BigDecimal("20.00"))),
                new Coordinates(12.9716, 77.5946));

        ApiException ex = assertThrows(
                ApiException.class,
                () -> orderService.createOrder(request, "idem-404", customer));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
    }

    @Test
    void blankIdempotencyKeyReturns400() {
        CreateOrderRequest request = new CreateOrderRequest(
                restaurantId,
                List.of(new OrderItemRequest("Tea", 1, new BigDecimal("20.00"))),
                new Coordinates(12.9716, 77.5946));

        ApiException ex = assertThrows(
                ApiException.class,
                () -> orderService.createOrder(request, "   ", customer));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }

    @Test
    void transitioningToReadyPublishesOrderReadyEventAndSetsTimestamp() {
        Order order = new Order(
                UUID.randomUUID(),
                customer.id(),
                restaurantId,
                new BigDecimal("200.00"),
                12.9716,
                77.5946,
                "idem-ready",
                "a".repeat(64),
                Instant.now());
        order.markPaid();
        order.applyStatus(OrderStatus.ACCEPTED, Instant.now());

        when(orderRepository.findByIdForUpdate(order.getId())).thenReturn(Optional.of(order));
        when(orderRepository.save(order)).thenReturn(order);

        AuthenticatedUser restaurant = new AuthenticatedUser(restaurantId, Role.RESTAURANT);
        OrderResponse response = orderService.updateOrderStatus(order.getId(), OrderStatus.READY, restaurant);

        assertEquals(OrderStatus.READY, response.status());
        assertNotNull(response.readyAt());

        ArgumentCaptor<OrderReadyEvent> readyCaptor = ArgumentCaptor.forClass(OrderReadyEvent.class);
        verify(eventPublisher).publishEvent(readyCaptor.capture());
        assertEquals(order.getId(), readyCaptor.getValue().orderId());

        ArgumentCaptor<OrderTrackingChangedEvent> trackingCaptor = ArgumentCaptor.forClass(OrderTrackingChangedEvent.class);
        verify(eventPublisher).publishEvent(trackingCaptor.capture());
        assertEquals(order.getId(), trackingCaptor.getValue().orderId());
        assertEquals(OrderStatus.READY, trackingCaptor.getValue().status());
        assertEquals(PaymentStatus.PAID, trackingCaptor.getValue().paymentStatus());
    }

    @Test
    void transitioningToAcceptedPublishesTrackingEventButNotOrderReadyEvent() {
        Order order = new Order(
                UUID.randomUUID(),
                customer.id(),
                restaurantId,
                new BigDecimal("200.00"),
                12.9716,
                77.5946,
                "idem-acc",
                "a".repeat(64),
                Instant.now());
        order.markPaid();

        when(orderRepository.findByIdForUpdate(order.getId())).thenReturn(Optional.of(order));
        when(orderRepository.save(order)).thenReturn(order);

        AuthenticatedUser restaurant = new AuthenticatedUser(restaurantId, Role.RESTAURANT);
        OrderResponse response = orderService.updateOrderStatus(order.getId(), OrderStatus.ACCEPTED, restaurant);

        assertEquals(OrderStatus.ACCEPTED, response.status());
        assertNotNull(response.acceptedAt());
        verify(eventPublisher, never()).publishEvent(any(OrderReadyEvent.class));
        ArgumentCaptor<OrderTrackingChangedEvent> trackingCaptor = ArgumentCaptor.forClass(OrderTrackingChangedEvent.class);
        verify(eventPublisher).publishEvent(trackingCaptor.capture());
        assertEquals(OrderStatus.ACCEPTED, trackingCaptor.getValue().status());
    }

    @Test
    void getOrderEnforcesOwnership() {
        UUID riderId = UUID.randomUUID();
        Order order = new Order(
                UUID.randomUUID(),
                customer.id(),
                restaurantId,
                new BigDecimal("120.00"),
                12.9716,
                77.5946,
                "idem-view",
                "a".repeat(64),
                Instant.now());
        order.assignRider(riderId);
        when(orderRepository.findByIdWithItems(order.getId())).thenReturn(Optional.of(order));

        assertEquals(order.getId(), orderService.getOrder(order.getId(), customer).id());
        assertEquals(order.getId(), orderService.getOrder(order.getId(), new AuthenticatedUser(restaurantId, Role.RESTAURANT)).id());
        assertEquals(order.getId(), orderService.getOrder(order.getId(), new AuthenticatedUser(riderId, Role.RIDER)).id());
        assertEquals(order.getId(), orderService.getOrder(order.getId(), new AuthenticatedUser(UUID.randomUUID(), Role.ADMIN)).id());

        ApiException ex = assertThrows(
                ApiException.class,
                () -> orderService.getOrder(order.getId(), new AuthenticatedUser(UUID.randomUUID(), Role.CUSTOMER)));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }
}
