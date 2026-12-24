package com.tomato.service;

import com.tomato.dto.NearbyRider;
import com.tomato.dto.SurgeStatusResponse;
import com.tomato.repository.DeliveryOfferRepository;
import com.tomato.repository.OrderRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Evaluates local demand vs. supply to switch dispatch between normal nearest-rider mode
 * and surge mode (expanded search radius + load-balanced candidate ranking).
 */
@Service
public class SurgeEvaluator {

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
        long unassignedReadyOrders = orderRepository.countUnassignedReadyOrders();
        int onlineNearbyRiders = riderLocationService
                .findNearbyOnlineRiders(lat, lng, defaultSearchRadiusKm, Integer.MAX_VALUE)
                .size();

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
        return new SurgeStatusResponse(
                lat,
                lng,
                unassignedReadyOrders,
                onlineNearbyRiders,
                ratio,
                surging,
                activeSearchRadiusKm,
                surgeThreshold,
                loadPenaltyKm);
    }

    public List<NearbyRider> rankCandidates(List<NearbyRider> candidates, boolean surging) {
        if (!surging || candidates.size() <= 1 || loadPenaltyKm == 0) {
            return candidates;
        }

        Instant now = clock.instant();
        return candidates.stream()
                .map(candidate -> new ScoredCandidate(candidate, score(candidate, now)))
                .sorted(Comparator
                        .comparingDouble(ScoredCandidate::score)
                        .thenComparingDouble(sc -> sc.rider().distanceKm()))
                .map(ScoredCandidate::rider)
                .toList();
    }

    private double score(NearbyRider candidate, Instant now) {
        long activeOrders = orderRepository.countActiveOrdersByRiderId(candidate.riderId());
        long pendingOffers = deliveryOfferRepository.countActivePendingOffersByRider(candidate.riderId(), now);
        long activeLoad = activeOrders + pendingOffers;
        return candidate.distanceKm() + activeLoad * loadPenaltyKm;
    }

    private record ScoredCandidate(NearbyRider rider, double score) {
    }
}
