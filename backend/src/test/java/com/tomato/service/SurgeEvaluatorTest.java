package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tomato.dto.NearbyRider;
import com.tomato.dto.SurgeStatusResponse;
import com.tomato.repository.DeliveryOfferRepository;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RiderCountProjection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SurgeEvaluatorTest {

    private static final Instant NOW = Instant.parse("2026-12-24T18:00:00Z");
    private static final double LAT = 12.9716;
    private static final double LNG = 77.5946;

    private OrderRepository orderRepository;
    private DeliveryOfferRepository deliveryOfferRepository;
    private RiderLocationService riderLocationService;
    private SurgeEvaluator surgeEvaluator;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        deliveryOfferRepository = mock(DeliveryOfferRepository.class);
        riderLocationService = mock(RiderLocationService.class);
        surgeEvaluator = new SurgeEvaluator(
                orderRepository,
                deliveryOfferRepository,
                riderLocationService,
                5.0,
                8.0,
                1.5,
                1.0,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void evaluatesNormalModeBelowThreshold() {
        when(orderRepository.countUnassignedReadyOrdersNear(LAT, LNG, 5.0)).thenReturn(2L);
        when(riderLocationService.findNearbyOnlineRiders(LAT, LNG, 5.0, Integer.MAX_VALUE))
                .thenReturn(List.of(nearby(1.0), nearby(2.0)));

        SurgeStatusResponse status = surgeEvaluator.evaluate(LAT, LNG);

        assertThat(status.unassignedReadyOrders()).isEqualTo(2L);
        assertThat(status.onlineNearbyRiders()).isEqualTo(2);
        assertThat(status.demandSupplyRatio()).isEqualTo(1.0);
        assertThat(status.surging()).isFalse();
        assertThat(status.activeSearchRadiusKm()).isEqualTo(5.0);
    }

    @Test
    void evaluatesSurgeModeAtOrAboveThresholdAndExpandsRadius() {
        when(orderRepository.countUnassignedReadyOrdersNear(LAT, LNG, 5.0)).thenReturn(3L);
        when(riderLocationService.findNearbyOnlineRiders(LAT, LNG, 5.0, Integer.MAX_VALUE))
                .thenReturn(List.of(nearby(1.0), nearby(2.0)));

        SurgeStatusResponse status = surgeEvaluator.evaluate(LAT, LNG);

        assertThat(status.demandSupplyRatio()).isEqualTo(1.5);
        assertThat(status.surging()).isTrue();
        assertThat(status.activeSearchRadiusKm()).isEqualTo(8.0);
    }

    @Test
    void evaluatesZeroOnlineRidersWithAndWithoutPendingOrders() {
        when(riderLocationService.findNearbyOnlineRiders(LAT, LNG, 5.0, Integer.MAX_VALUE))
                .thenReturn(List.of());

        when(orderRepository.countUnassignedReadyOrdersNear(LAT, LNG, 5.0)).thenReturn(0L);
        SurgeStatusResponse calm = surgeEvaluator.evaluate(LAT, LNG);
        assertThat(calm.surging()).isFalse();
        assertThat(calm.demandSupplyRatio()).isEqualTo(0.0);
        assertThat(calm.activeSearchRadiusKm()).isEqualTo(5.0);

        when(orderRepository.countUnassignedReadyOrdersNear(LAT, LNG, 5.0)).thenReturn(2L);
        SurgeStatusResponse surging = surgeEvaluator.evaluate(LAT, LNG);
        assertThat(surging.surging()).isTrue();
        assertThat(surging.demandSupplyRatio()).isEqualTo(2.0);
        assertThat(surging.activeSearchRadiusKm()).isEqualTo(8.0);
    }

    @Test
    void rankCandidatesPreservesDistanceOrderWhenNotSurging() {
        NearbyRider closerBusy = nearby(0.5);
        NearbyRider fartherIdle = nearby(1.0);

        List<NearbyRider> ranked = surgeEvaluator.rankCandidates(List.of(closerBusy, fartherIdle), false);

        assertThat(ranked).containsExactly(closerBusy, fartherIdle);
        verifyNoInteractions(orderRepository, deliveryOfferRepository);
    }

    @Test
    void rankCandidatesAppliesLoadPenaltyDuringSurgeUsingBatchedQueries() {
        NearbyRider closerBusy = nearby(0.5); // 1 active + 1 pending = 2 => score 0.5 + 2.0 = 2.5
        NearbyRider fartherIdle = nearby(1.2); // 0 active + 0 pending = 0 => score 1.2
        NearbyRider midLight = nearby(0.9); // 1 active + 0 pending = 1 => score 1.9

        when(orderRepository.countActiveOrdersByRiderIds(anyCollection()))
                .thenReturn(List.of(
                        count(closerBusy.riderId(), 1L),
                        count(midLight.riderId(), 1L)));
        when(deliveryOfferRepository.countActivePendingOffersByRiderIds(anyCollection(), eq(NOW)))
                .thenReturn(List.of(count(closerBusy.riderId(), 1L)));

        List<NearbyRider> ranked = surgeEvaluator.rankCandidates(List.of(closerBusy, midLight, fartherIdle), true);

        assertThat(ranked).containsExactly(fartherIdle, midLight, closerBusy);
    }

    @Test
    void rankCandidatesBreaksScoreTiesByDistance() {
        NearbyRider closerWithLoad = nearby(0.5); // 1 active => score 1.5
        NearbyRider fartherIdle = nearby(1.5); // 0 active => score 1.5

        when(orderRepository.countActiveOrdersByRiderIds(anyCollection()))
                .thenReturn(List.of(count(closerWithLoad.riderId(), 1L)));
        when(deliveryOfferRepository.countActivePendingOffersByRiderIds(anyCollection(), eq(NOW)))
                .thenReturn(List.of());

        List<NearbyRider> ranked = surgeEvaluator.rankCandidates(List.of(fartherIdle, closerWithLoad), true);

        assertThat(ranked).containsExactly(closerWithLoad, fartherIdle);
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new SurgeEvaluator(
                orderRepository, deliveryOfferRepository, riderLocationService,
                5.0, 4.0, 1.5, 1.0, Clock.fixed(NOW, ZoneOffset.UTC)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new SurgeEvaluator(
                orderRepository, deliveryOfferRepository, riderLocationService,
                5.0, 8.0, 0.0, 1.0, Clock.fixed(NOW, ZoneOffset.UTC)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new SurgeEvaluator(
                orderRepository, deliveryOfferRepository, riderLocationService,
                5.0, 8.0, 1.5, -0.5, Clock.fixed(NOW, ZoneOffset.UTC)))
                .isInstanceOf(IllegalStateException.class);
    }

    private static RiderCountProjection count(UUID riderId, long value) {
        return new RiderCountProjection() {
            @Override
            public UUID getRiderId() {
                return riderId;
            }

            @Override
            public long getCount() {
                return value;
            }
        };
    }

    private static NearbyRider nearby(double distanceKm) {
        return new NearbyRider(UUID.randomUUID(), LAT, LNG, distanceKm, NOW);
    }
}
