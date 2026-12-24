package com.tomato.service;

import com.tomato.dto.Coordinates;
import com.tomato.entity.Order;
import com.tomato.entity.Restaurant;
import com.tomato.entity.Rider;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Checks whether a READY order can share a route with a rider's single active order.
 *
 * Rules:
 * - Rider capacity must be at least 2 (strict pair batching: max 2 orders per batch).
 * - The rider must have exactly one other active order (READY or PICKED_UP) not yet in a batch.
 * - Pickup distance between restaurants must be <= batchPickupRadiusKm.
 * - Drop-off distance between delivery locations must be <= batchDropoffRadiusKm.
 */
@Service
public class RouteBatchingService {

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final EtaCalculator etaCalculator;
    private final double pickupRadiusKm;
    private final double dropoffRadiusKm;

    public RouteBatchingService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            EtaCalculator etaCalculator,
            @Value("${app.dispatch.batch-pickup-radius-km:0.5}") double pickupRadiusKm,
            @Value("${app.dispatch.batch-dropoff-radius-km:1.5}") double dropoffRadiusKm) {
        if (pickupRadiusKm < 0 || dropoffRadiusKm < 0) {
            throw new IllegalStateException("Batching radii must be non-negative");
        }
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.etaCalculator = etaCalculator;
        this.pickupRadiusKm = pickupRadiusKm;
        this.dropoffRadiusKm = dropoffRadiusKm;
    }

    /**
     * Used during dispatch, before the candidate order is assigned to the rider.
     */
    public Optional<Order> findCompatiblePartnerForDispatch(
            Order candidateOrder,
            Restaurant candidateRestaurant,
            Rider rider) {
        return findCompatiblePartner(candidateOrder, candidateRestaurant, rider, null);
    }

    /**
     * Used during offer acceptance, after the order has already been assigned to the rider.
     */
    public Optional<Order> findCompatiblePartnerForAccept(
            Order acceptedOrder,
            Restaurant acceptedRestaurant,
            Rider rider) {
        return findCompatiblePartner(acceptedOrder, acceptedRestaurant, rider, acceptedOrder.getId());
    }

    private Optional<Order> findCompatiblePartner(
            Order targetOrder,
            Restaurant targetRestaurant,
            Rider rider,
            UUID excludedOrderId) {
        if (rider.getCapacity() < 2) {
            return Optional.empty();
        }

        List<Order> otherActiveOrders = orderRepository.findActiveOrdersByRiderId(rider.getId()).stream()
                .filter(order -> !order.getId().equals(targetOrder.getId()))
                .filter(order -> excludedOrderId == null || !order.getId().equals(excludedOrderId))
                .toList();
        if (otherActiveOrders.size() != 1) {
            return Optional.empty();
        }

        Order activeOrder = otherActiveOrders.getFirst();
        if (activeOrder.getBatchId() != null) {
            return Optional.empty();
        }

        Restaurant activeRestaurant = restaurantRepository.findById(activeOrder.getRestaurantId()).orElse(null);
        if (activeRestaurant == null) {
            return Optional.empty();
        }

        return isCompatible(targetOrder, targetRestaurant, activeOrder, activeRestaurant)
                ? Optional.of(activeOrder)
                : Optional.empty();
    }

    public boolean isCompatible(
            Order orderA,
            Restaurant restaurantA,
            Order orderB,
            Restaurant restaurantB) {
        double pickupDistanceKm = etaCalculator.haversineKm(
                new Coordinates(restaurantA.getLat(), restaurantA.getLng()),
                new Coordinates(restaurantB.getLat(), restaurantB.getLng()));
        if (pickupDistanceKm > pickupRadiusKm) {
            return false;
        }

        double dropoffDistanceKm = etaCalculator.haversineKm(
                new Coordinates(orderA.getDeliveryLat(), orderA.getDeliveryLng()),
                new Coordinates(orderB.getDeliveryLat(), orderB.getDeliveryLng()));
        return dropoffDistanceKm <= dropoffRadiusKm;
    }
}
