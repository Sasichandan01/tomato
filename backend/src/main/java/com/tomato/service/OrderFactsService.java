package com.tomato.service;

import com.tomato.dto.Coordinates;
import com.tomato.dto.EtaEstimate;
import com.tomato.dto.RiderLocationSnapshot;
import com.tomato.dto.SupportDelayClassification;
import com.tomato.dto.SupportFactsBundle;
import com.tomato.dto.SupportOrderFacts;
import com.tomato.dto.SupportTrackingFacts;
import com.tomato.entity.DelayReason;
import com.tomato.entity.DeliveryOfferStatus;
import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import com.tomato.entity.Restaurant;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.repository.DeliveryOfferRepository;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import com.tomato.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ground-truth read tools exposed to the support assistant.
 * Delay reasons are classified purely by deterministic rules in code so the LLM cannot invent them.
 */
@Service
public class OrderFactsService {

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final DeliveryOfferRepository deliveryOfferRepository;
    private final RiderLocationService riderLocationService;
    private final EtaCalculator etaCalculator;
    private final long paymentPendingDelayMinutes;
    private final long restaurantPrepDelayMinutes;
    private final long deliveryDelayMinutes;
    private final Clock clock;

    @Autowired
    public OrderFactsService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            DeliveryOfferRepository deliveryOfferRepository,
            RiderLocationService riderLocationService,
            EtaCalculator etaCalculator,
            @Value("${app.support.payment-pending-delay-minutes:5}") long paymentPendingDelayMinutes,
            @Value("${app.support.restaurant-prep-delay-minutes:15}") long restaurantPrepDelayMinutes,
            @Value("${app.support.delivery-delay-minutes:10}") long deliveryDelayMinutes) {
        this(
                orderRepository,
                restaurantRepository,
                deliveryOfferRepository,
                riderLocationService,
                etaCalculator,
                paymentPendingDelayMinutes,
                restaurantPrepDelayMinutes,
                deliveryDelayMinutes,
                Clock.systemUTC());
    }

    OrderFactsService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            DeliveryOfferRepository deliveryOfferRepository,
            RiderLocationService riderLocationService,
            EtaCalculator etaCalculator,
            long paymentPendingDelayMinutes,
            long restaurantPrepDelayMinutes,
            long deliveryDelayMinutes,
            Clock clock) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.deliveryOfferRepository = deliveryOfferRepository;
        this.riderLocationService = riderLocationService;
        this.etaCalculator = etaCalculator;
        this.paymentPendingDelayMinutes = paymentPendingDelayMinutes;
        this.restaurantPrepDelayMinutes = restaurantPrepDelayMinutes;
        this.deliveryDelayMinutes = deliveryDelayMinutes;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public void authorizeAccess(UUID orderId, AuthenticatedUser actor) {
        Order order = loadOrder(orderId);
        ensureCanAccess(order, actor);
    }

    @Transactional(readOnly = true)
    public SupportOrderFacts getOrderStatus(UUID orderId) {
        Order order = loadOrder(orderId);
        Restaurant restaurant = loadRestaurant(order.getRestaurantId());
        return buildOrderFacts(order, restaurant);
    }

    @Transactional(readOnly = true)
    public SupportTrackingFacts getDeliveryEtaAndLocation(UUID orderId) {
        Order order = loadOrder(orderId);
        Restaurant restaurant = loadRestaurant(order.getRestaurantId());
        return buildTrackingFacts(order, restaurant);
    }

    @Transactional(readOnly = true)
    public SupportDelayClassification classifyDelayReason(UUID orderId) {
        Order order = loadOrder(orderId);
        Restaurant restaurant = loadRestaurant(order.getRestaurantId());
        SupportOrderFacts orderFacts = buildOrderFacts(order, restaurant);
        SupportTrackingFacts trackingFacts = buildTrackingFacts(order, restaurant);
        return classify(orderFacts, trackingFacts, clock.instant());
    }

    @Transactional(readOnly = true)
    public SupportFactsBundle getFactsBundle(UUID orderId) {
        Order order = loadOrder(orderId);
        Restaurant restaurant = loadRestaurant(order.getRestaurantId());
        SupportOrderFacts orderFacts = buildOrderFacts(order, restaurant);
        SupportTrackingFacts trackingFacts = buildTrackingFacts(order, restaurant);
        SupportDelayClassification delay = classify(orderFacts, trackingFacts, clock.instant());
        return new SupportFactsBundle(orderFacts, trackingFacts, delay);
    }

    private Order loadOrder(UUID orderId) {
        return orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Order not found"));
    }

    private Restaurant loadRestaurant(UUID restaurantId) {
        return restaurantRepository.findById(restaurantId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Restaurant not found"));
    }

    private void ensureCanAccess(Order order, AuthenticatedUser actor) {
        if (actor.role() == Role.ADMIN) {
            return;
        }
        boolean isOwnerCustomer = actor.role() == Role.CUSTOMER && order.getCustomerId().equals(actor.id());
        if (!isOwnerCustomer) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Access denied for this order");
        }
    }

    private SupportOrderFacts buildOrderFacts(Order order, Restaurant restaurant) {
        boolean hasPendingOffer = deliveryOfferRepository.existsByOrderIdAndStatus(
                order.getId(), DeliveryOfferStatus.PENDING);
        long expiredOfferCount = deliveryOfferRepository.countByOrderIdAndStatus(
                order.getId(), DeliveryOfferStatus.EXPIRED);

        return new SupportOrderFacts(
                order.getId(),
                order.getStatus(),
                order.getPaymentStatus(),
                restaurant.getId(),
                restaurant.getName(),
                order.getRiderId() != null,
                order.getCreatedAt(),
                order.getAcceptedAt(),
                order.getReadyAt(),
                order.getPickedUpAt(),
                order.getDeliveredAt(),
                order.getCancelledAt(),
                hasPendingOffer,
                expiredOfferCount);
    }

    private SupportTrackingFacts buildTrackingFacts(Order order, Restaurant restaurant) {
        Optional<RiderLocationSnapshot> riderSnapshot = order.getRiderId() != null
                ? riderLocationService.getRiderLocation(order.getRiderId())
                : Optional.empty();

        Coordinates restaurantCoords = new Coordinates(restaurant.getLat(), restaurant.getLng());
        Coordinates deliveryCoords = new Coordinates(order.getDeliveryLat(), order.getDeliveryLng());
        Coordinates riderCoords = riderSnapshot
                .map(snapshot -> new Coordinates(snapshot.lat(), snapshot.lng()))
                .orElse(null);

        EtaEstimate eta = etaCalculator.estimate(order.getStatus(), restaurantCoords, deliveryCoords, riderCoords);
        RiderLocationSnapshot snapshot = riderSnapshot.orElse(null);

        return new SupportTrackingFacts(
                order.getRiderId() != null,
                snapshot != null ? snapshot.lat() : null,
                snapshot != null ? snapshot.lng() : null,
                snapshot != null ? snapshot.online() : null,
                snapshot != null ? snapshot.lastSeenAt() : null,
                eta.distanceKm(),
                eta.etaSeconds(),
                eta.etaMinutes());
    }

    private SupportDelayClassification classify(
            SupportOrderFacts order,
            SupportTrackingFacts tracking,
            Instant now) {
        OrderStatus status = order.status();
        if (status == OrderStatus.DELIVERED) {
            return new SupportDelayClassification(DelayReason.DELIVERED, "Order has already been delivered.");
        }
        if (status == OrderStatus.CANCELLED) {
            return new SupportDelayClassification(DelayReason.CANCELLED, "Order has been cancelled.");
        }

        if (status == OrderStatus.PLACED) {
            long minutesSincePlaced = minutesBetween(order.createdAt(), now);
            if (order.paymentStatus() == PaymentStatus.UNPAID) {
                if (minutesSincePlaced >= paymentPendingDelayMinutes) {
                    return new SupportDelayClassification(
                            DelayReason.PAYMENT_PENDING,
                            "Payment has been pending for " + minutesSincePlaced
                                    + " minute(s), so the restaurant cannot accept the order yet.");
                }
                return new SupportDelayClassification(
                        DelayReason.ON_TIME,
                        "Order is placed and waiting for payment confirmation.");
            }
            if (minutesSincePlaced >= paymentPendingDelayMinutes) {
                return new SupportDelayClassification(
                        DelayReason.WAITING_FOR_RESTAURANT,
                        "Payment is confirmed, and the order has been waiting for restaurant acceptance for "
                                + minutesSincePlaced + " minute(s).");
            }
            return new SupportDelayClassification(
                    DelayReason.ON_TIME,
                    "Payment is confirmed and the order is awaiting restaurant acceptance.");
        }

        if (status == OrderStatus.ACCEPTED) {
            Instant start = order.acceptedAt() != null ? order.acceptedAt() : order.createdAt();
            long minutesPreparing = minutesBetween(start, now);
            if (minutesPreparing >= restaurantPrepDelayMinutes) {
                return new SupportDelayClassification(
                        DelayReason.WAITING_FOR_RESTAURANT,
                        "Restaurant has been preparing this order for " + minutesPreparing + " minute(s).");
            }
            return new SupportDelayClassification(
                    DelayReason.ON_TIME,
                    "Restaurant is preparing your order.");
        }

        if (status == OrderStatus.READY) {
            if (!order.riderAssigned()) {
                if (order.expiredOfferCount() > 0) {
                    return new SupportDelayClassification(
                            DelayReason.OFFER_TIMED_OUT,
                            order.expiredOfferCount()
                                    + " rider offer(s) timed out while assigning this order. Dispatch is retrying nearby riders.");
                }
                if (order.hasPendingOffer()) {
                    return new SupportDelayClassification(
                            DelayReason.ON_TIME,
                            "Order is ready and a delivery offer is pending with a nearby rider.");
                }
                return new SupportDelayClassification(
                        DelayReason.NO_RIDER_AVAILABLE,
                        "No free rider is currently available. The system will retry dispatch automatically.");
            }

            if (!Boolean.TRUE.equals(tracking.riderOnline())) {
                return new SupportDelayClassification(
                        DelayReason.RIDER_SILENT,
                        "Assigned rider has not sent a recent location update.");
            }
            Instant readyAt = order.readyAt() != null ? order.readyAt() : order.createdAt();
            long minutesSinceReady = minutesBetween(readyAt, now);
            if (minutesSinceReady >= deliveryDelayMinutes) {
                return new SupportDelayClassification(
                        DelayReason.RIDER_ASSIGNED_DELAY,
                        "Rider is assigned, but pickup is taking longer than expected ("
                                + minutesSinceReady + " minute(s) since ready).");
            }
            return new SupportDelayClassification(
                    DelayReason.ON_TIME,
                    "Order is ready and the assigned rider is heading to the restaurant.");
        }

        // PICKED_UP
        if (!Boolean.TRUE.equals(tracking.riderOnline())) {
            return new SupportDelayClassification(
                    DelayReason.RIDER_SILENT,
                    "Assigned rider has not sent a recent location update while delivering.");
        }
        Instant pickedUpAt = order.pickedUpAt() != null ? order.pickedUpAt() : order.createdAt();
        long minutesInTransit = minutesBetween(pickedUpAt, now);
        if (minutesInTransit >= deliveryDelayMinutes) {
            return new SupportDelayClassification(
                    DelayReason.RIDER_ASSIGNED_DELAY,
                    "Rider picked up the order " + minutesInTransit
                            + " minute(s) ago, so delivery is taking longer than expected.");
        }
        return new SupportDelayClassification(
                DelayReason.ON_TIME,
                "Rider has picked up your order and is on the way.");
    }

    private static long minutesBetween(Instant start, Instant end) {
        if (start == null || end == null || !end.isAfter(start)) {
            return 0;
        }
        return Duration.between(start, end).toMinutes();
    }
}
