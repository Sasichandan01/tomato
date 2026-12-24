package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.Restaurant;
import com.tomato.entity.Rider;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RouteBatchingServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-24T17:00:00Z");

    private OrderRepository orderRepository;
    private RestaurantRepository restaurantRepository;
    private RouteBatchingService routeBatchingService;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        restaurantRepository = mock(RestaurantRepository.class);
        routeBatchingService = new RouteBatchingService(
                orderRepository,
                restaurantRepository,
                new EtaCalculator(25),
                0.5,
                1.5);
    }

    @Test
    void returnsPartnerWhenPickupAndDropoffAreWithinRadii() {
        UUID riderId = UUID.randomUUID();
        Rider rider = new Rider(riderId, 2, NOW);
        Restaurant restA = new Restaurant(UUID.randomUUID(), "Rest A", 12.9716, 77.5946);
        Restaurant restB = new Restaurant(UUID.randomUUID(), "Rest B", 12.9730, 77.5950); // ~0.16 km
        Order active = order(restA.getId(), 12.9816, 77.6046);
        Order candidate = order(restB.getId(), 12.9850, 77.6060); // ~0.41 km

        when(orderRepository.findActiveOrdersByRiderId(riderId)).thenReturn(List.of(active));
        when(restaurantRepository.findById(restA.getId())).thenReturn(Optional.of(restA));

        Optional<Order> partner = routeBatchingService.findCompatiblePartnerForDispatch(candidate, restB, rider);

        assertThat(partner).contains(active);
    }

    @Test
    void rejectsWhenPickupDistanceExceedsRadius() {
        UUID riderId = UUID.randomUUID();
        Rider rider = new Rider(riderId, 2, NOW);
        Restaurant restA = new Restaurant(UUID.randomUUID(), "Rest A", 12.9716, 77.5946);
        Restaurant restB = new Restaurant(UUID.randomUUID(), "Rest B", 12.9816, 77.5946); // ~1.11 km > 0.5 km
        Order active = order(restA.getId(), 12.9900, 77.6000);
        Order candidate = order(restB.getId(), 12.9905, 77.6005);

        when(orderRepository.findActiveOrdersByRiderId(riderId)).thenReturn(List.of(active));
        when(restaurantRepository.findById(restA.getId())).thenReturn(Optional.of(restA));

        assertThat(routeBatchingService.findCompatiblePartnerForDispatch(candidate, restB, rider)).isEmpty();
    }

    @Test
    void rejectsWhenDropoffDistanceExceedsRadius() {
        UUID riderId = UUID.randomUUID();
        Rider rider = new Rider(riderId, 2, NOW);
        Restaurant restA = new Restaurant(UUID.randomUUID(), "Rest A", 12.9716, 77.5946);
        Order active = order(restA.getId(), 12.9800, 77.6000);
        Order candidate = order(restA.getId(), 13.0050, 77.6000); // ~2.78 km > 1.5 km

        when(orderRepository.findActiveOrdersByRiderId(riderId)).thenReturn(List.of(active));
        when(restaurantRepository.findById(restA.getId())).thenReturn(Optional.of(restA));

        assertThat(routeBatchingService.findCompatiblePartnerForDispatch(candidate, restA, rider)).isEmpty();
    }

    @Test
    void rejectsWhenRiderCapacityIsLessThanTwo() {
        UUID riderId = UUID.randomUUID();
        Rider rider = new Rider(riderId, 1, NOW);
        Restaurant rest = new Restaurant(UUID.randomUUID(), "Rest A", 12.9716, 77.5946);
        Order candidate = order(rest.getId(), 12.9800, 77.6000);

        assertThat(routeBatchingService.findCompatiblePartnerForDispatch(candidate, rest, rider)).isEmpty();
    }

    @Test
    void rejectsWhenActiveOrderAlreadyBelongsToBatch() {
        UUID riderId = UUID.randomUUID();
        Rider rider = new Rider(riderId, 3, NOW);
        Restaurant rest = new Restaurant(UUID.randomUUID(), "Rest A", 12.9716, 77.5946);
        Order active = order(rest.getId(), 12.9800, 77.6000);
        active.assignBatch(UUID.randomUUID());
        Order candidate = order(rest.getId(), 12.9805, 77.6005);

        when(orderRepository.findActiveOrdersByRiderId(riderId)).thenReturn(List.of(active));

        assertThat(routeBatchingService.findCompatiblePartnerForDispatch(candidate, rest, rider)).isEmpty();
    }

    @Test
    void rejectsWhenRiderAlreadyHasTwoOtherActiveOrders() {
        UUID riderId = UUID.randomUUID();
        Rider rider = new Rider(riderId, 3, NOW);
        Restaurant rest = new Restaurant(UUID.randomUUID(), "Rest A", 12.9716, 77.5946);
        Order active1 = order(rest.getId(), 12.9800, 77.6000);
        Order active2 = order(rest.getId(), 12.9805, 77.6005);
        Order candidate = order(rest.getId(), 12.9810, 77.6010);

        when(orderRepository.findActiveOrdersByRiderId(riderId)).thenReturn(List.of(active1, active2));

        assertThat(routeBatchingService.findCompatiblePartnerForDispatch(candidate, rest, rider)).isEmpty();
    }

    @Test
    void findCompatiblePartnerForAcceptExcludesAcceptedOrderItself() {
        UUID riderId = UUID.randomUUID();
        Rider rider = new Rider(riderId, 2, NOW);
        Restaurant rest = new Restaurant(UUID.randomUUID(), "Rest A", 12.9716, 77.5946);
        Order existing = order(rest.getId(), 12.9800, 77.6000);
        Order accepted = order(rest.getId(), 12.9820, 77.6010);
        existing.assignRider(riderId);
        accepted.assignRider(riderId);

        when(orderRepository.findActiveOrdersByRiderId(riderId)).thenReturn(List.of(existing, accepted));
        when(restaurantRepository.findById(rest.getId())).thenReturn(Optional.of(rest));

        Optional<Order> partner = routeBatchingService.findCompatiblePartnerForAccept(accepted, rest, rider);

        assertThat(partner).contains(existing);
    }

    private static Order order(UUID restaurantId, double deliveryLat, double deliveryLng) {
        UUID id = UUID.randomUUID();
        Order order = new Order(
                id, UUID.randomUUID(), restaurantId, new BigDecimal("200.00"),
                deliveryLat, deliveryLng, "key-" + id, "hash-" + id, NOW);
        order.markPaid();
        order.applyStatus(OrderStatus.ACCEPTED, NOW);
        order.applyStatus(OrderStatus.READY, NOW);
        return order;
    }
}
