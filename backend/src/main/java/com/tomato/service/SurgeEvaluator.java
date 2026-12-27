package com.tomato.service;

import com.tomato.dto.NearbyRider;
import com.tomato.dto.SurgeStatusResponse;
import com.tomato.repository.DeliveryOfferRepository;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RiderCountProjection;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Evaluates local demand vs. supply to switch dispatch between normal nearest-rider mode
 * and surge mode (expanded search radius + load-balanced candidate ranking).
 */
@Service
public class SurgeEvaluator {

    public record SurgeEvaluation(
            SurgeStatusResponse status,
            List<NearbyRider> nearbyRiders,
            double evaluatedRadiusKm
    ) {
    }

    private final OrderRepository orderRepository;
    private final DeliveryOfferRepository deliveryOfferRepository;
    private final RiderLocationService riderLocationService;
    private final double defaultSearchRadiusKm;
    private final double surgeSearchRadiusKm;
    private final double surgeThreshold;
    private final double loadPenaltyKm;
    private final Clock clock;

    @Autowired
    public SurgeEvaluator(
            OrderRepository orderRepository,
            DeliveryOfferRepository deliveryOfferRepository,
            RiderLocationService riderLocationService,
            @Value("${app.rider.default-search-radius-km:5}") double defaultSearchRadiusKm,
            @Value("${app.dispatch.surge-search-radius-km:8}") double surgeSearchRadiusKm,
            @Value("${app.dispatch.surge-threshold:1.5}") double surgeThreshold,
            @Value("${app.dispatch.surge-load-penalty-km:1.0}") double loadPenaltyKm) {
        this(
                orderRepository,
                deliveryOfferRepository,
                riderLocationService,
                defaultSearchRadiusKm,
                surgeSearchRadiusKm,
                surgeThreshold,
                loadPenaltyKm,
                Clock.systemUTC());
    }

    SurgeEvaluator(
            OrderRepository orderRepository,
            DeliveryOfferRepository deliveryOfferRepository,
            RiderLocationService riderLocationService,
            double defaultSearchRadiusKm,
            double surgeSearchRadiusKm,
            double surgeThreshold,
            double loadPenaltyKm,
            Clock clock) {
        if (defaultSearchRadiusKm <= 0) {
            throw new IllegalStateException("app.rider.default-search-radius-km must be positive");
        }
        if (surgeSearchRadiusKm < defaultSearchRadiusKm) {
            throw new IllegalStateException(
                    "app.dispatch.surge-search-radius-km must be >= app.rider.default-search-radius-km");
        }
        if (surgeThreshold <= 0) {
            throw new IllegalStateException("app.dispatch.surge-threshold must be positive");
        }
        if (loadPenaltyKm < 0) {
            throw new IllegalStateException("app.dispatch.surge-load-penalty-km must be non-negative");
        }
        this.orderRepository = orderRepository;
        this.deliveryOfferRepository = deliveryOfferRepository;
        this.riderLocationService = riderLocationService;
        this.defaultSearchRadiusKm = defaultSearchRadiusKm;
        this.surgeSearchRadiusKm = surgeSearchRadiusKm;
        this.surgeThreshold = surgeThreshold;
        this.loadPenaltyKm = loadPenaltyKm;
        this.clock = clock;
    }

    public SurgeStatusResponse evaluate(double lat, double lng) {
        return evaluateWithCandidates(lat, lng).status();
    }

    public SurgeEvaluation evaluateWithCandidates(double lat, double lng) {
        long unassignedReadyOrders = orderRepository.countUnassignedReadyOrdersNear(
                lat, lng, defaultSearchRadiusKm);
        List<NearbyRider> nearbyRiders = riderLocationService
                .findNearbyOnlineRiders(lat, lng, defaultSearchRadiusKm, Integer.MAX_VALUE);
        int onlineNearbyRiders = nearbyRiders.size();

        double ratio;
        boolean surging;
        if (onlineNearbyRiders == 0) {
            ratio = unassignedReadyOrders;
            surging = unassignedReadyOrders > 0;
        } else {
            ratio = unassignedReadyOrders / (double) onlineNearbyRiders;
            surging = ratio >= surgeThreshold;
        }

        double activeSearchRadiusKm = surging ? surgeSearchRadiusKm : defaultSearchRadiusKm;
        SurgeStatusResponse status = new SurgeStatusResponse(
                lat,
                lng,
                unassignedReadyOrders,
                onlineNearbyRiders,
                ratio,
                surging,
                activeSearchRadiusKm,
                surgeThreshold,
                loadPenaltyKm);
        return new SurgeEvaluation(status, nearbyRiders, defaultSearchRadiusKm);
    }

    public List<NearbyRider> rankCandidates(List<NearbyRider> candidates, boolean surging) {
        if (!surging || candidates.size() <= 1 || loadPenaltyKm == 0) {
            return candidates;
        }

        List<UUID> riderIds = candidates.stream().map(NearbyRider::riderId).toList();
        Instant now = clock.instant();
        Map<UUID, Long> activeOrderCounts = toCountMap(orderRepository.countActiveOrdersByRiderIds(riderIds));
        Map<UUID, Long> pendingOfferCounts = toCountMap(
                deliveryOfferRepository.countActivePendingOffersByRiderIds(riderIds, now));

        return candidates.stream()
                .map(candidate -> {
                    long activeLoad = activeOrderCounts.getOrDefault(candidate.riderId(), 0L)
                            + pendingOfferCounts.getOrDefault(candidate.riderId(), 0L);
                    return new ScoredCandidate(candidate, candidate.distanceKm() + activeLoad * loadPenaltyKm);
                })
                .sorted(Comparator
                        .comparingDouble(ScoredCandidate::score)
                        .thenComparingDouble(sc -> sc.rider().distanceKm()))
                .map(ScoredCandidate::rider)
                .toList();
    }

    private static Map<UUID, Long> toCountMap(List<RiderCountProjection> projections) {
        Map<UUID, Long> counts = new HashMap<>();
        if (projections != null) {
            for (RiderCountProjection projection : projections) {
                counts.put(projection.getRiderId(), projection.getCount());
            }
        }
        return counts;
    }

    private record ScoredCandidate(NearbyRider rider, double score) {
    }
}
