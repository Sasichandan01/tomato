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
import com.tomato.repository.RiderRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
 * Each attempt uses a {@code REQUIRES_NEW} transaction so a conflict on one rider moves cleanly to the next.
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
            @Value("${app.dispatch.candidate-limit:50}") int candidateLimit,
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

        SurgeStatusResponse surge = surgeEvaluator.evaluate(restaurant.getLat(), restaurant.getLng());
        List<NearbyRider> candidates = riderLocationService.findNearbyOnlineRiders(
                restaurant.getLat(),
                restaurant.getLng(),
                surge.activeSearchRadiusKm(),
                candidateLimit);
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        candidates = surgeEvaluator.rankCandidates(candidates, surge.surging());

        Set<UUID> excludedRiders = new HashSet<>(deliveryOfferRepository.findPreviouslyFailedRiderIds(orderId));
        Set<UUID> unavailableRiders = new HashSet<>();

        // Pass 1: prefer the nearest eligible rider who already has 1 compatible active order (route batching).
        for (NearbyRider candidate : candidates) {
            if (excludedRiders.contains(candidate.riderId())) {
                continue;
            }
            AttemptResult result = tryCreateOffer(orderId, candidate.riderId(), restaurant, true);
            if (result.offer() != null) {
                return Optional.of(result.offer());
            }
            if (result.stop()) {
                return Optional.empty();
            }
            if (result.unavailable()) {
                unavailableRiders.add(candidate.riderId());
            }
        }

        // Pass 2: fall back to the nearest eligible rider in distance order.
        for (NearbyRider candidate : candidates) {
            if (excludedRiders.contains(candidate.riderId()) || unavailableRiders.contains(candidate.riderId())) {
                continue;
            }
            AttemptResult result = tryCreateOffer(orderId, candidate.riderId(), restaurant, false);
            if (result.offer() != null) {
                return Optional.of(result.offer());
            }
            if (result.stop()) {
                return Optional.empty();
            }
        }
        return Optional.empty();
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
            return AttemptResult.UNAVAILABLE;
        }

        Rider rider = lockedRider.get();
        Instant now = clock.instant();
        long activeOrders = orderRepository.countActiveOrdersByRiderId(riderId);
        long pendingOffers = deliveryOfferRepository.countActivePendingOffersByRider(riderId, now);
        if (activeOrders + pendingOffers >= rider.getCapacity()) {
            return AttemptResult.UNAVAILABLE;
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

    private static TransactionTemplate requiresNewTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    private record AttemptResult(DeliveryOffer offer, boolean stop, boolean unavailable) {
        static final AttemptResult TRY_NEXT = new AttemptResult(null, false, false);
        static final AttemptResult UNAVAILABLE = new AttemptResult(null, false, true);
        static final AttemptResult STOP_ORDER = new AttemptResult(null, true, false);

        static AttemptResult created(DeliveryOffer offer) {
            return new AttemptResult(offer, true, false);
        }
    }
}
