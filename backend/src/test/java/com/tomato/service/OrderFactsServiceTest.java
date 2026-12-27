package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tomato.dto.RiderLocationSnapshot;
import com.tomato.dto.SupportDelayClassification;
import com.tomato.entity.DelayReason;
import com.tomato.entity.DeliveryOfferStatus;
import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.Restaurant;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.repository.DeliveryOfferRepository;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import com.tomato.security.AuthenticatedUser;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class OrderFactsServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");

    private OrderRepository orderRepository;
    private RestaurantRepository restaurantRepository;
    private DeliveryOfferRepository deliveryOfferRepository;
    private RiderLocationService riderLocationService;
    private OrderFactsService service;

    private UUID customerId;
    private UUID restaurantId;
    private UUID riderId;
    private UUID orderId;
    private Restaurant restaurant;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        restaurantRepository = mock(RestaurantRepository.class);
        deliveryOfferRepository = mock(DeliveryOfferRepository.class);
        riderLocationService = mock(RiderLocationService.class);

        service = new OrderFactsService(
                orderRepository,
                restaurantRepository,
                deliveryOfferRepository,
                riderLocationService,
                new EtaCalculator(25.0),
                5,
                15,
                10,
                Clock.fixed(NOW, ZoneOffset.UTC));

        customerId = UUID.randomUUID();
        restaurantId = UUID.randomUUID();
        riderId = UUID.randomUUID();
        orderId = UUID.randomUUID();
        restaurant = new Restaurant(restaurantId, "Spice Garden", 12.9716, 77.5946);
        when(restaurantRepository.findById(restaurantId)).thenReturn(Optional.of(restaurant));
    }

    @Test
    void authorizeAccessAllowsOwnerCustomerAndAdminOnly() {
        Order order = newOrder(NOW.minus(Duration.ofMinutes(2)));
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));

        service.authorizeAccess(orderId, new AuthenticatedUser(customerId, Role.CUSTOMER));
        service.authorizeAccess(orderId, new AuthenticatedUser(UUID.randomUUID(), Role.ADMIN));

        assertThatThrownBy(() -> service.authorizeAccess(orderId, new AuthenticatedUser(UUID.randomUUID(), Role.CUSTOMER)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThatThrownBy(() -> service.authorizeAccess(orderId, new AuthenticatedUser(restaurantId, Role.RESTAURANT)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThatThrownBy(() -> service.authorizeAccess(orderId, new AuthenticatedUser(riderId, Role.RIDER)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void authorizeAccessReturns404WhenOrderMissing() {
        when(orderRepository.findById(orderId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.authorizeAccess(orderId, new AuthenticatedUser(customerId, Role.CUSTOMER)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getStatus())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void classifiesUnpaidPlacedOrders() {
        Order freshOrder = newOrder(NOW.minus(Duration.ofMinutes(2)));
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(freshOrder));
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.ON_TIME);

        Order staleOrder = newOrder(NOW.minus(Duration.ofMinutes(6)));
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(staleOrder));
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.PAYMENT_PENDING);
    }

    @Test
    void classifiesPaidPlacedOrderWaitingForRestaurant() {
        Order order = newOrder(NOW.minus(Duration.ofMinutes(6)));
        order.markPaid();
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));

        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.WAITING_FOR_RESTAURANT);
    }

    @Test
    void classifiesAcceptedPrepOnTimeAndDelayed() {
        Order onTime = newOrder(NOW.minus(Duration.ofMinutes(12)));
        onTime.markPaid();
        onTime.applyStatus(OrderStatus.ACCEPTED, NOW.minus(Duration.ofMinutes(10)));
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(onTime));
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.ON_TIME);

        Order delayed = newOrder(NOW.minus(Duration.ofMinutes(20)));
        delayed.markPaid();
        delayed.applyStatus(OrderStatus.ACCEPTED, NOW.minus(Duration.ofMinutes(16)));
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(delayed));
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.WAITING_FOR_RESTAURANT);
    }

    @Test
    void classifiesReadyUnassignedStates() {
        Order order = newOrder(NOW.minus(Duration.ofMinutes(10)));
        order.markPaid();
        order.applyStatus(OrderStatus.ACCEPTED, NOW.minus(Duration.ofMinutes(8)));
        order.applyStatus(OrderStatus.READY, NOW.minus(Duration.ofMinutes(2)));
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));

        when(deliveryOfferRepository.existsByOrderIdAndStatus(orderId, DeliveryOfferStatus.PENDING)).thenReturn(false);
        when(deliveryOfferRepository.countByOrderIdAndStatus(orderId, DeliveryOfferStatus.EXPIRED)).thenReturn(0L);
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.NO_RIDER_AVAILABLE);

        when(deliveryOfferRepository.existsByOrderIdAndStatus(orderId, DeliveryOfferStatus.PENDING)).thenReturn(true);
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.ON_TIME);

        // An active pending offer takes precedence over earlier expired offers.
        when(deliveryOfferRepository.countByOrderIdAndStatus(orderId, DeliveryOfferStatus.EXPIRED)).thenReturn(2L);
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.ON_TIME);

        when(deliveryOfferRepository.existsByOrderIdAndStatus(orderId, DeliveryOfferStatus.PENDING)).thenReturn(false);
        SupportDelayClassification timedOut = service.classifyDelayReason(orderId);
        assertThat(timedOut.reason()).isEqualTo(DelayReason.OFFER_TIMED_OUT);
        assertThat(timedOut.summary()).contains("2");
    }

    @Test
    void classifiesReadyWithAssignedRiderStates() {
        Order order = newOrder(NOW.minus(Duration.ofMinutes(20)));
        order.markPaid();
        order.applyStatus(OrderStatus.ACCEPTED, NOW.minus(Duration.ofMinutes(18)));
        order.applyStatus(OrderStatus.READY, NOW.minus(Duration.ofMinutes(3)));
        order.assignRider(riderId);
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));

        when(riderLocationService.getRiderLocation(riderId))
                .thenReturn(Optional.of(new RiderLocationSnapshot(riderId, 12.97, 77.59, NOW.minusSeconds(90), false)));
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.RIDER_SILENT);

        when(riderLocationService.getRiderLocation(riderId))
                .thenReturn(Optional.of(new RiderLocationSnapshot(riderId, 12.97, 77.59, NOW.minusSeconds(5), true)));
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.ON_TIME);

        order.applyStatus(OrderStatus.READY, NOW.minus(Duration.ofMinutes(12)));
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.RIDER_ASSIGNED_DELAY);
    }

    @Test
    void classifiesPickedUpAndTerminalStates() {
        Order order = newOrder(NOW.minus(Duration.ofMinutes(30)));
        order.markPaid();
        order.applyStatus(OrderStatus.ACCEPTED, NOW.minus(Duration.ofMinutes(28)));
        order.applyStatus(OrderStatus.READY, NOW.minus(Duration.ofMinutes(20)));
        order.assignRider(riderId);
        order.applyStatus(OrderStatus.PICKED_UP, NOW.minus(Duration.ofMinutes(5)));
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));

        when(riderLocationService.getRiderLocation(riderId)).thenReturn(Optional.empty());
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.RIDER_SILENT);

        when(riderLocationService.getRiderLocation(riderId))
                .thenReturn(Optional.of(new RiderLocationSnapshot(riderId, 12.98, 77.60, NOW.minusSeconds(4), true)));
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.ON_TIME);

        order.applyStatus(OrderStatus.PICKED_UP, NOW.minus(Duration.ofMinutes(11)));
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.RIDER_ASSIGNED_DELAY);

        order.applyStatus(OrderStatus.DELIVERED, NOW.minus(Duration.ofMinutes(1)));
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.DELIVERED);

        order.applyStatus(OrderStatus.CANCELLED, NOW);
        assertThat(service.classifyDelayReason(orderId).reason()).isEqualTo(DelayReason.CANCELLED);
    }

    private Order newOrder(Instant createdAt) {
        return new Order(
                orderId,
                customerId,
                restaurantId,
                new BigDecimal("250.00"),
                12.9850,
                77.6050,
                "key-1",
                "hash-1",
                createdAt);
    }
}
