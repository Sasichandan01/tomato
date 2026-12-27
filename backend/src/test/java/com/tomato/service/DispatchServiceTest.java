package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tomato.dto.NearbyRider;
import com.tomato.dto.SurgeStatusResponse;
import com.tomato.entity.DeliveryOffer;
import com.tomato.entity.DeliveryOfferStatus;
import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.Restaurant;
import com.tomato.entity.Rider;
import com.tomato.repository.DeliveryOfferRepository;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import com.tomato.repository.RiderRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

class DispatchServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-24T18:00:00Z");

    private OrderRepository orderRepository;
    private RestaurantRepository restaurantRepository;
    private RiderRepository riderRepository;
    private DeliveryOfferRepository deliveryOfferRepository;
    private RiderLocationService riderLocationService;
    private RouteBatchingService routeBatchingService;
    private SurgeEvaluator surgeEvaluator;
    private DispatchService dispatchService;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        restaurantRepository = mock(RestaurantRepository.class);
        riderRepository = mock(RiderRepository.class);
        deliveryOfferRepository = mock(DeliveryOfferRepository.class);
        riderLocationService = mock(RiderLocationService.class);
        routeBatchingService = mock(RouteBatchingService.class);
        surgeEvaluator = mock(SurgeEvaluator.class);
        dispatchService = new DispatchService(
                orderRepository,
                restaurantRepository,
                riderRepository,
                deliveryOfferRepository,
                riderLocationService,
                routeBatchingService,
                surgeEvaluator,
                TransactionOperations.withoutTransaction(),
                200,
                30,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void dispatchUsesExpandedRadiusAndRankedOrderDuringSurge() {
        UUID orderId = UUID.randomUUID();
        Restaurant restaurant = new Restaurant(UUID.randomUUID(), "Rest A", 12.9716, 77.5946);
        Order order = readyOrder(orderId, restaurant.getId());

        UUID closerBusyId = UUID.randomUUID();
        UUID fartherIdleId = UUID.randomUUID();
        NearbyRider closerBusy = new NearbyRider(closerBusyId, 12.972, 77.595, 0.5, NOW);
        NearbyRider fartherIdle = new NearbyRider(fartherIdleId, 12.978, 77.600, 1.2, NOW);
        Rider closerRider = new Rider(closerBusyId, 2, NOW);
        Rider fartherRider = new Rider(fartherIdleId, 2, NOW);

        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(deliveryOfferRepository.existsByOrderIdAndStatus(orderId, DeliveryOfferStatus.PENDING)).thenReturn(false);
        when(restaurantRepository.findById(restaurant.getId())).thenReturn(Optional.of(restaurant));
        SurgeStatusResponse surge = new SurgeStatusResponse(12.9716, 77.5946, 5L, 2, 2.5, true, 8.0, 1.5, 1.0);
        when(surgeEvaluator.evaluateWithCandidates(12.9716, 77.5946))
                .thenReturn(new SurgeEvaluator.SurgeEvaluation(surge, List.of(closerBusy), 5.0));
        when(riderLocationService.findNearbyOnlineRiders(12.9716, 77.5946, 8.0, 200))
                .thenReturn(List.of(closerBusy, fartherIdle));
        when(surgeEvaluator.rankCandidates(List.of(closerBusy, fartherIdle), true))
                .thenReturn(List.of(fartherIdle, closerBusy));
        when(deliveryOfferRepository.findPreviouslyFailedRiderIds(orderId)).thenReturn(List.of());
        when(riderRepository.findAllById(anyCollection())).thenReturn(List.of(closerRider, fartherRider));
        when(orderRepository.countActiveOrdersByRiderIds(anyCollection())).thenReturn(List.of());
        when(deliveryOfferRepository.countActivePendingOffersByRiderIds(anyCollection(), eq(NOW))).thenReturn(List.of());
        when(riderRepository.findByIdForUpdate(fartherIdleId)).thenReturn(Optional.of(fartherRider));
        when(orderRepository.countActiveOrdersByRiderId(fartherIdleId)).thenReturn(0L);
        when(deliveryOfferRepository.countActivePendingOffersByRider(eq(fartherIdleId), eq(NOW))).thenReturn(0L);
        when(deliveryOfferRepository.saveAndFlush(any(DeliveryOffer.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        Optional<DeliveryOffer> result = dispatchService.dispatchOrder(orderId);

        assertThat(result).isPresent();
        assertThat(result.get().getRiderId()).isEqualTo(fartherIdleId);
        verify(riderLocationService).findNearbyOnlineRiders(12.9716, 77.5946, 8.0, 200);
    }

    @Test
    void dispatchReusesEvaluatedCandidatesWithoutDuplicateGeosearchWhenNotSurging() {
        UUID orderId = UUID.randomUUID();
        Restaurant restaurant = new Restaurant(UUID.randomUUID(), "Rest A", 12.9716, 77.5946);
        Order order = readyOrder(orderId, restaurant.getId());

        UUID nearestId = UUID.randomUUID();
        NearbyRider nearest = new NearbyRider(nearestId, 12.972, 77.595, 0.5, NOW);
        Rider nearestRider = new Rider(nearestId, 2, NOW);

        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(deliveryOfferRepository.existsByOrderIdAndStatus(orderId, DeliveryOfferStatus.PENDING)).thenReturn(false);
        when(restaurantRepository.findById(restaurant.getId())).thenReturn(Optional.of(restaurant));
        SurgeStatusResponse surge = new SurgeStatusResponse(12.9716, 77.5946, 1L, 3, 0.33, false, 5.0, 1.5, 1.0);
        when(surgeEvaluator.evaluateWithCandidates(12.9716, 77.5946))
                .thenReturn(new SurgeEvaluator.SurgeEvaluation(surge, List.of(nearest), 5.0));
        when(surgeEvaluator.rankCandidates(List.of(nearest), false)).thenReturn(List.of(nearest));
        when(deliveryOfferRepository.findPreviouslyFailedRiderIds(orderId)).thenReturn(List.of());
        when(riderRepository.findAllById(anyCollection())).thenReturn(List.of(nearestRider));
        when(orderRepository.countActiveOrdersByRiderIds(anyCollection())).thenReturn(List.of());
        when(deliveryOfferRepository.countActivePendingOffersByRiderIds(anyCollection(), eq(NOW))).thenReturn(List.of());
        when(riderRepository.findByIdForUpdate(nearestId)).thenReturn(Optional.of(nearestRider));
        when(orderRepository.countActiveOrdersByRiderId(nearestId)).thenReturn(0L);
        when(deliveryOfferRepository.countActivePendingOffersByRider(eq(nearestId), eq(NOW))).thenReturn(0L);
        when(deliveryOfferRepository.saveAndFlush(any(DeliveryOffer.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        Optional<DeliveryOffer> result = dispatchService.dispatchOrder(orderId);

        assertThat(result).isPresent();
        assertThat(result.get().getRiderId()).isEqualTo(nearestId);
        verify(riderLocationService, never()).findNearbyOnlineRiders(
                any(Double.class), any(Double.class), any(Double.class), any(Integer.class));
    }

    @Test
    void dispatchRetriesPreviouslyFailedRiderWhenNoUnattemptedRiderRemains() {
        UUID orderId = UUID.randomUUID();
        Restaurant restaurant = new Restaurant(UUID.randomUUID(), "Rest A", 12.9716, 77.5946);
        Order order = readyOrder(orderId, restaurant.getId());

        UUID onlyRiderId = UUID.randomUUID();
        NearbyRider onlyCandidate = new NearbyRider(onlyRiderId, 12.972, 77.595, 0.5, NOW);
        Rider onlyRider = new Rider(onlyRiderId, 2, NOW);

        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(deliveryOfferRepository.existsByOrderIdAndStatus(orderId, DeliveryOfferStatus.PENDING)).thenReturn(false);
        when(restaurantRepository.findById(restaurant.getId())).thenReturn(Optional.of(restaurant));
        SurgeStatusResponse surge = new SurgeStatusResponse(12.9716, 77.5946, 1L, 1, 1.0, false, 5.0, 1.5, 1.0);
        when(surgeEvaluator.evaluateWithCandidates(12.9716, 77.5946))
                .thenReturn(new SurgeEvaluator.SurgeEvaluation(surge, List.of(onlyCandidate), 5.0));
        when(surgeEvaluator.rankCandidates(List.of(onlyCandidate), false)).thenReturn(List.of(onlyCandidate));
        when(deliveryOfferRepository.findPreviouslyFailedRiderIds(orderId)).thenReturn(List.of(onlyRiderId));
        when(riderRepository.findAllById(anyCollection())).thenReturn(List.of(onlyRider));
        when(orderRepository.countActiveOrdersByRiderIds(anyCollection())).thenReturn(List.of());
        when(deliveryOfferRepository.countActivePendingOffersByRiderIds(anyCollection(), eq(NOW))).thenReturn(List.of());
        when(riderRepository.findByIdForUpdate(onlyRiderId)).thenReturn(Optional.of(onlyRider));
        when(orderRepository.countActiveOrdersByRiderId(onlyRiderId)).thenReturn(0L);
        when(deliveryOfferRepository.countActivePendingOffersByRider(eq(onlyRiderId), eq(NOW))).thenReturn(0L);
        when(deliveryOfferRepository.saveAndFlush(any(DeliveryOffer.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        Optional<DeliveryOffer> result = dispatchService.dispatchOrder(orderId);

        assertThat(result).isPresent();
        assertThat(result.get().getRiderId()).isEqualTo(onlyRiderId);
    }

    private static Order readyOrder(UUID orderId, UUID restaurantId) {
        Order order = new Order(
                orderId, UUID.randomUUID(), restaurantId, new BigDecimal("200.00"),
                12.9816, 77.6046, "key-" + orderId, "hash-" + orderId, NOW);
        order.markPaid();
        order.applyStatus(OrderStatus.ACCEPTED, NOW);
        order.applyStatus(OrderStatus.READY, NOW);
        return order;
    }
}
