package com.tomato.service;

import com.tomato.dto.Coordinates;
import com.tomato.dto.EtaEstimate;
import com.tomato.entity.OrderStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Estimates remaining delivery distance and travel time using haversine distance
 * divided by a constant average city speed.
 *
 * Assumptions:
 * - Straight-line (haversine) distance approximates route distance.
 * - Pre-pickup statuses include rider -> restaurant (when assigned) plus restaurant -> customer.
 * - PICKED_UP uses rider -> customer when rider location is known, else restaurant -> customer.
 * - Terminal statuses (DELIVERED, CANCELLED) return zero distance and zero ETA.
 */
@Component
public class EtaCalculator {

    private static final double EARTH_RADIUS_KM = 6371.0;

    private final double averageSpeedKmh;

    public EtaCalculator(@Value("${app.tracking.average-speed-kmh:25}") double averageSpeedKmh) {
        if (averageSpeedKmh <= 0) {
            throw new IllegalStateException("app.tracking.average-speed-kmh must be positive");
        }
        this.averageSpeedKmh = averageSpeedKmh;
    }

    public EtaEstimate estimate(
            OrderStatus status,
            Coordinates restaurantLocation,
            Coordinates deliveryLocation,
            Coordinates riderLocation) {
        if (status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED) {
            return new EtaEstimate(0.0, 0, 0.0);
        }

        double distanceKm;
        if (status == OrderStatus.PICKED_UP) {
            Coordinates origin = riderLocation != null ? riderLocation : restaurantLocation;
            distanceKm = haversineKm(origin, deliveryLocation);
        } else {
            double restaurantToCustomer = haversineKm(restaurantLocation, deliveryLocation);
            double riderToRestaurant = riderLocation != null
                    ? haversineKm(riderLocation, restaurantLocation)
                    : 0.0;
            distanceKm = riderToRestaurant + restaurantToCustomer;
        }

        int etaSeconds = distanceKm == 0.0
                ? 0
                : (int) Math.ceil((distanceKm / averageSpeedKmh) * 3600.0);
        double etaMinutes = round(etaSeconds / 60.0, 1);
        return new EtaEstimate(round(distanceKm, 2), etaSeconds, etaMinutes);
    }

    public double haversineKm(Coordinates from, Coordinates to) {
        double lat1 = Math.toRadians(from.lat());
        double lat2 = Math.toRadians(to.lat());
        double deltaLat = Math.toRadians(to.lat() - from.lat());
        double deltaLng = Math.toRadians(to.lng() - from.lng());

        double sinHalfLat = Math.sin(deltaLat / 2.0);
        double sinHalfLng = Math.sin(deltaLng / 2.0);
        double a = sinHalfLat * sinHalfLat
                + Math.cos(lat1) * Math.cos(lat2) * sinHalfLng * sinHalfLng;
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return EARTH_RADIUS_KM * c;
    }

    private static double round(double value, int scale) {
        return BigDecimal.valueOf(value)
                .setScale(scale, RoundingMode.HALF_UP)
                .doubleValue();
    }
}
