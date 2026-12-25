package com.tomato.service;

import com.tomato.dto.AcceptOfferResponse;
import com.tomato.dto.OfferItemResponse;
import com.tomato.dto.RiderOffersResponse;
import com.tomato.entity.DeliveryOffer;
import com.tomato.entity.DeliveryOfferStatus;
import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import com.tomato.entity.Restaurant;
import com.tomato.entity.Rider;
import com.tomato.entity.Role;
import com.tomato.event.OrderTrackingChangedEvent;
import com.tomato.exception.ApiException;
import com.tomato.repository.DeliveryOfferRepository;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import com.tomato.repository.RiderRepository;
import com.tomato.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OfferService {

    private final DeliveryOfferRepository deliveryOfferRepository;
    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RouteBatchingService routeBatchingService;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;

    @Autowired
    public OfferService(
            DeliveryOfferRepository deliveryOfferRepository,
            OrderRepository orderRepository,
            RiderRepository riderRepository,
            RestaurantRepository restaurantRepository,
            RouteBatchingService routeBatchingService,
            ApplicationEventPublisher eventPublisher) {
        this(
                deliveryOfferRepository,
                orderRepository,
                riderRepository,
                restaurantRepository,
                routeBatchingService,
                eventPublisher,
                Clock.systemUTC());
    }

    OfferService(
            DeliveryOfferRepository deliveryOfferRepository,
            OrderRepository orderRepository,
            RiderRepository riderRepository,
            RestaurantRepository restaurantRepository,
            RouteBatchingService routeBatchingService,
            Clock clock) {
        this(
                deliveryOfferRepository,
                orderRepository,
                riderRepository,
                restaurantRepository,
                routeBatchingService,
                event -> {},
                clock);
    }

    OfferService(
            DeliveryOfferRepository deliveryOfferRepository,
            OrderRepository orderRepository,
            RiderRepository riderRepository,
            RestaurantRepository restaurantRepository,
            RouteBatchingService routeBatchingService,
            ApplicationEventPublisher eventPublisher,
            Clock clock) {
        this.deliveryOfferRepository = deliveryOfferRepository;
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.restaurantRepository = restaurantRepository;
        this.routeBatchingService = routeBatchingService;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public RiderOffersResponse getPendingOffers(UUID riderId, AuthenticatedUser actor) {
        ensureRiderOrAdmin(riderId, actor);
        ensureRiderExistsForAdmin(riderId, actor);

        Instant now = clock.instant();
        List<OfferItemResponse> offers = deliveryOfferRepository.findActivePendingOffersByRider(riderId, now)
                .stream()
                .map(offer -> new OfferItemResponse(offer.getId(), offer.getOrderId()))
                .toList();
        return new RiderOffersResponse(offers);
    }

    /**
     * Accepts a pending offer atomically using lock order {@code rider -> delivery_offers -> orders}
     * (matching {@link DispatchService}) to avoid deadlocks and double assignment.
     * Any failed conditional update or capacity overflow throws {@code 409} and rolls back the transaction.
     */
    @Transactional
    public AcceptOfferResponse acceptOffer(UUID riderId, UUID offerId, AuthenticatedUser actor) {
        ensureRiderOrAdmin(riderId, actor);
        ensureRiderExistsForAdmin(riderId, actor);

        DeliveryOffer offer = deliveryOfferRepository.findById(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Offer not found"));
        if (!offer.getRiderId().equals(riderId)) {
            throw new ApiException(HttpStatus.CONFLICT, "Offer is not assigned to this rider");
        }

        // Serialize accepts and new offers for the same rider so capacity is never exceeded.
        Rider rider = riderRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Rider not found"));

        Instant now = clock.instant();
        int updatedOffers = deliveryOfferRepository.acceptOfferIfPending(offerId, riderId, now);
        if (updatedOffers != 1) {
            throw new ApiException(HttpStatus.CONFLICT, "Offer is expired or no longer pending");
        }

        int updatedOrders = orderRepository.assignRiderIfReady(offer.getOrderId(), riderId);
        if (updatedOrders != 1) {
            throw new ApiException(HttpStatus.CONFLICT, "Order is already assigned or no longer ready");
        }

        long activeOrders = orderRepository.countActiveOrdersByRiderId(riderId);
        if (activeOrders > rider.getCapacity()) {
            throw new ApiException(HttpStatus.CONFLICT, "Rider capacity exceeded");
        }

        if (activeOrders == 2 && rider.getCapacity() >= 2) {
            assignBatchIfCompatible(offer.getOrderId(), rider);
        }

        // READY orders are guaranteed PAID by OrderStateMachine.
        eventPublisher.publishEvent(new OrderTrackingChangedEvent(
                offer.getOrderId(), OrderStatus.READY, PaymentStatus.PAID, riderId, now));

        return new AcceptOfferResponse(offerId, offer.getOrderId(), riderId, DeliveryOfferStatus.ACCEPTED);
    }

    private void assignBatchIfCompatible(UUID acceptedOrderId, Rider rider) {
        Order acceptedOrder = orderRepository.findById(acceptedOrderId).orElse(null);
        if (acceptedOrder == null) {
            return;
        }
        Restaurant acceptedRestaurant = restaurantRepository.findById(acceptedOrder.getRestaurantId()).orElse(null);
        if (acceptedRestaurant == null) {
            return;
        }
        routeBatchingService.findCompatiblePartnerForAccept(acceptedOrder, acceptedRestaurant, rider)
                .ifPresent(partner -> {
                    UUID batchId = UUID.randomUUID();
                    orderRepository.assignBatchToOrders(
                            List.of(partner.getId(), acceptedOrder.getId()),
                            rider.getId(),
                            batchId);
                });
    }

    private void ensureRiderOrAdmin(UUID riderId, AuthenticatedUser actor) {
        boolean isOwnerRider = actor.role() == Role.RIDER && actor.id().equals(riderId);
        boolean isAdmin = actor.role() == Role.ADMIN;
        if (!isOwnerRider && !isAdmin) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Only the rider or an admin can access these offers");
        }
    }

    private void ensureRiderExistsForAdmin(UUID riderId, AuthenticatedUser actor) {
        // Skip Postgres existence check on the rider's own hot path (their JWT proves they exist).
        // Verify existence when an admin acts on a rider's behalf.
        if (actor.role() == Role.ADMIN && !riderRepository.existsById(riderId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Rider not found");
        }
    }
}
