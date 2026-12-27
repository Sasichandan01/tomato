package com.tomato.service;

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
import com.tomato.repository.RiderCountProjection;
import com.tomato.repository.RiderRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Assigns a READY order to the best eligible online rider in two passes:
 * (1) prefer a rider with one compatible active order for route batching, then
 * (2) fall back to the nearest (or surge-ranked) eligible rider.
 * Candidate loads and batch compatibility are pre-filtered in bulk before opening a
 * {@code REQUIRES_NEW} transaction to lock the chosen rider(s).
 */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final DeliveryOfferRepository deliveryOfferRepository;
    private final RiderLocationService riderLocationService;
    private final RouteBatchingService routeBatchingService;
    private final SurgeEvaluator surgeEvaluator;
    private final TransactionOperations newTx;
    private final int candidateLimit;
    private final Duration offerTtl;
    private final Clock clock;

    @Autowired
    public DispatchService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            DeliveryOfferRepository deliveryOfferRepository,
            RiderLocationService riderLocationService,
            RouteBatchingService routeBatchingService,
            SurgeEvaluator surgeEvaluator,
            PlatformTransactionManager transactionManager,
            @Value("${app.dispatch.candidate-limit:200}") int candidateLimit,
            @Value("${app.dispatch.offer-ttl-seconds:30}") long offerTtlSeconds) {
        this(
                orderRepository,
                restaurantRepository,
                riderRepository,
                deliveryOfferRepository,
                riderLocationService,
                routeBatchingService,
                surgeEvaluator,
                requiresNewTemplate(transactionManager),
                candidateLimit,
                offerTtlSeconds,
                Clock.systemUTC());
    }

    DispatchService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            DeliveryOfferRepository deliveryOfferRepository,
            RiderLocationService riderLocationService,
            RouteBatchingService routeBatchingService,
            SurgeEvaluator surgeEvaluator,
            TransactionOperations newTx,
            int candidateLimit,
            long offerTtlSeconds,
            Clock clock) {
        if (offerTtlSeconds <= 0) {
            throw new IllegalStateException("app.dispatch.offer-ttl-seconds must be positive");
        }
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.deliveryOfferRepository = deliveryOfferRepository;
        this.riderLocationService = riderLocationService;
        this.routeBatchingService = routeBatchingService;
        this.surgeEvaluator = surgeEvaluator;
        this.newTx = newTx;
        this.candidateLimit = candidateLimit;
        this.offerTtl = Duration.ofSeconds(offerTtlSeconds);
        this.clock = clock;
    }

    public Optional<DeliveryOffer> dispatchOrder(UUID orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            return Optional.empty();
        }
        if (deliveryOfferRepository.existsByOrderIdAndStatus(orderId, DeliveryOfferStatus.PENDING)) {
            return Optional.empty();
        }

        Restaurant restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        if (restaurant == null) {
            log.warn("Restaurant {} not found while dispatching order {}", order.getRestaurantId(), orderId);
            return Optional.empty();
        }

        SurgeEvaluator.SurgeEvaluation evaluation = surgeEvaluator.evaluateWithCandidates(
                restaurant.getLat(), restaurant.getLng());
        SurgeStatusResponse surge = evaluation.status();

        List<NearbyRider> candidates;
        if (surge.activeSearchRadiusKm() > evaluation.evaluatedRadiusKm()) {
            candidates = riderLocationService.findNearbyOnlineRiders(
                    restaurant.getLat(),
                    restaurant.getLng(),
                    surge.activeSearchRadiusKm(),
                    candidateLimit);
        } else {
            List<NearbyRider> evaluated = evaluation.nearbyRiders();
            candidates = evaluated.size() > candidateLimit ? evaluated.subList(0, candidateLimit) : evaluated;
        }
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        candidates = surgeEvaluator.rankCandidates(candidates, surge.surging());

        Set<UUID> excludedRiders = new HashSet<>(deliveryOfferRepository.findPreviouslyFailedRiderIds(orderId));
        List<NearbyRider> unattempted = new ArrayList<>(candidates.size());
        List<NearbyRider> previouslyFailed = new ArrayList<>();
        for (NearbyRider candidate : candidates) {
            if (excludedRiders.contains(candidate.riderId())) {
                previouslyFailed.add(candidate);
            } else {
                unattempted.add(candidate);
            }
        }

        Instant now = clock.instant();
        DispatchAttempt attempt = tryDispatchFromCandidates(order, restaurant, unattempted, now);
        if (attempt.offer() != null) {
            return Optional.of(attempt.offer());
        }
        if (attempt.stop()) {
            return Optional.empty();
        }

        // If every nearby eligible rider previously expired or rejected, retry them so orders do not stall forever.
        if (!previouslyFailed.isEmpty()) {
            DispatchAttempt retry = tryDispatchFromCandidates(order, restaurant, previouslyFailed, now);
            if (retry.offer() != null) {
                return Optional.of(retry.offer());
            }
        }
        return Optional.empty();
    }

    private DispatchAttempt tryDispatchFromCandidates(
            Order order,
            Restaurant restaurant,
            List<NearbyRider> candidates,
            Instant now) {
        if (candidates.isEmpty()) {
            return DispatchAttempt.NO_MATCH;
        }

        List<UUID> candidateIds = candidates.stream().map(NearbyRider::riderId).toList();
        Map<UUID, Rider> ridersById = riderRepository.findAllById(candidateIds).stream()
                .collect(Collectors.toMap(Rider::getId, Function.identity()));
        Map<UUID, Long> activeOrderCounts = toCountMap(orderRepository.countActiveOrdersByRiderIds(candidateIds));
        Map<UUID, Long> pendingOfferCounts = toCountMap(
                deliveryOfferRepository.countActivePendingOffersByRiderIds(candidateIds, now));

        List<NearbyRider> eligible = new ArrayList<>(candidates.size());
        List<UUID> batchCandidateRiderIds = new ArrayList<>();
        for (NearbyRider candidate : candidates) {
            UUID riderId = candidate.riderId();
            Rider rider = ridersById.get(riderId);
            if (rider == null) {
                continue;
            }
            long activeOrders = activeOrderCounts.getOrDefault(riderId, 0L);
            long pendingOffers = pendingOfferCounts.getOrDefault(riderId, 0L);
            if (activeOrders + pendingOffers >= rider.getCapacity()) {
                continue;
            }
            eligible.add(candidate);
            if (rider.getCapacity() >= 2 && activeOrders == 1L) {
                batchCandidateRiderIds.add(riderId);
            }
        }

        if (eligible.isEmpty()) {
            return DispatchAttempt.NO_MATCH;
        }

        Set<UUID> compatibleBatchRiderIds = findCompatibleBatchRiderIds(order, restaurant, batchCandidateRiderIds);

        List<NearbyRider> batchPass = new ArrayList<>();
        List<NearbyRider> fallbackPass = new ArrayList<>(eligible.size());
        for (NearbyRider candidate : eligible) {
            if (compatibleBatchRiderIds.contains(candidate.riderId())) {
                batchPass.add(candidate);
            } else {
                fallbackPass.add(candidate);
            }
        }

        // Pass 1: prefer the nearest eligible rider who already has 1 compatible active order (route batching).
        for (NearbyRider candidate : batchPass) {
            AttemptResult result = tryCreateOffer(order.getId(), candidate.riderId(), restaurant, true);
            if (result.offer() != null) {
                return DispatchAttempt.offered(result.offer());
            }
            if (result.stop()) {
                return DispatchAttempt.STOP;
            }
        }

        // Pass 2: fall back to the nearest eligible rider in distance (or surge-ranked) order.
        for (NearbyRider candidate : fallbackPass) {
            AttemptResult result = tryCreateOffer(order.getId(), candidate.riderId(), restaurant, false);
            if (result.offer() != null) {
                return DispatchAttempt.offered(result.offer());
            }
            if (result.stop()) {
                return DispatchAttempt.STOP;
            }
        }
        return DispatchAttempt.NO_MATCH;
    }

    private Set<UUID> findCompatibleBatchRiderIds(
            Order order,
            Restaurant restaurant,
            List<UUID> batchCandidateRiderIds) {
        if (batchCandidateRiderIds.isEmpty()) {
            return Set.of();
        }
        List<Order> activeOrders = orderRepository.findActiveOrdersByRiderIds(batchCandidateRiderIds);
        Map<UUID, List<Order>> ordersByRider = new HashMap<>();
        Set<UUID> restaurantIds = new HashSet<>();
        for (Order activeOrder : activeOrders) {
            if (activeOrder.getId().equals(order.getId())) {
                continue;
            }
            ordersByRider.computeIfAbsent(activeOrder.getRiderId(), ignored -> new ArrayList<>()).add(activeOrder);
            restaurantIds.add(activeOrder.getRestaurantId());
        }
        if (restaurantIds.isEmpty()) {
            return Set.of();
        }
        Map<UUID, Restaurant> restaurantsById = restaurantRepository.findAllById(restaurantIds).stream()
                .collect(Collectors.toMap(Restaurant::getId, Function.identity()));

        Set<UUID> compatible = new HashSet<>();
        for (Map.Entry<UUID, List<Order>> entry : ordersByRider.entrySet()) {
            List<Order> riderOrders = entry.getValue();
            if (riderOrders.size() != 1) {
                continue;
            }
            Order activeOrder = riderOrders.getFirst();
            if (activeOrder.getBatchId() != null) {
                continue;
            }
            Restaurant activeRestaurant = restaurantsById.get(activeOrder.getRestaurantId());
            if (activeRestaurant != null
                    && routeBatchingService.isCompatible(order, restaurant, activeOrder, activeRestaurant)) {
                compatible.add(entry.getKey());
            }
        }
        return compatible;
    }

    private AttemptResult tryCreateOffer(
            UUID orderId,
            UUID riderId,
            Restaurant restaurant,
            boolean requireBatchMatch) {
        try {
            AttemptResult result = newTx.execute(
                    status -> createOfferInTx(orderId, riderId, restaurant, requireBatchMatch));
            return result != null ? result : AttemptResult.TRY_NEXT;
        } catch (DataIntegrityViolationException ex) {
            // Another worker already inserted a PENDING offer for this order (partial unique index).
            log.debug("Concurrent pending offer detected for order {}", orderId);
            return AttemptResult.STOP_ORDER;
        }
    }

    private AttemptResult createOfferInTx(
            UUID orderId,
            UUID riderId,
            Restaurant restaurant,
            boolean requireBatchMatch) {
        // Lock rider first (same lock order as acceptOffer: rider -> delivery_offers -> orders) to prevent deadlocks.
        Optional<Rider> lockedRider = riderRepository.findByIdForUpdate(riderId);
        if (lockedRider.isEmpty()) {
            return AttemptResult.TRY_NEXT;
        }

        Rider rider = lockedRider.get();
        Instant now = clock.instant();
        long activeOrders = orderRepository.countActiveOrdersByRiderId(riderId);
        long pendingOffers = deliveryOfferRepository.countActivePendingOffersByRider(riderId, now);
        if (activeOrders + pendingOffers >= rider.getCapacity()) {
            return AttemptResult.TRY_NEXT;
        }

        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            return AttemptResult.STOP_ORDER;
        }
        if (deliveryOfferRepository.existsByOrderIdAndStatus(orderId, DeliveryOfferStatus.PENDING)) {
            return AttemptResult.STOP_ORDER;
        }

        if (requireBatchMatch && routeBatchingService.findCompatiblePartnerForDispatch(order, restaurant, rider).isEmpty()) {
            return AttemptResult.TRY_NEXT;
        }

        DeliveryOffer offer = new DeliveryOffer(
                UUID.randomUUID(),
                orderId,
                riderId,
                DeliveryOfferStatus.PENDING,
                now.plus(offerTtl),
                now);
        DeliveryOffer saved = deliveryOfferRepository.saveAndFlush(offer);
        return AttemptResult.created(saved);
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

    private static TransactionTemplate requiresNewTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    private record DispatchAttempt(DeliveryOffer offer, boolean stop) {
        static final DispatchAttempt NO_MATCH = new DispatchAttempt(null, false);
        static final DispatchAttempt STOP = new DispatchAttempt(null, true);

        static DispatchAttempt offered(DeliveryOffer offer) {
            return new DispatchAttempt(offer, true);
        }
    }

    private record AttemptResult(DeliveryOffer offer, boolean stop) {
        static final AttemptResult TRY_NEXT = new AttemptResult(null, false);
        static final AttemptResult STOP_ORDER = new AttemptResult(null, true);

        static AttemptResult created(DeliveryOffer offer) {
            return new AttemptResult(offer, true);
        }
    }
}
