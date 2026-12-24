package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.tomato.dto.Coordinates;
import com.tomato.dto.EtaEstimate;
import com.tomato.entity.OrderStatus;
import org.junit.jupiter.api.Test;

class EtaCalculatorTest {

    private final EtaCalculator calculator = new EtaCalculator(25.0);

    @Test
    void rejectsNonPositiveAverageSpeed() {
        assertThatThrownBy(() -> new EtaCalculator(0)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new EtaCalculator(-10)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void haversineDistanceIsZeroForSameCoordinates() {
        Coordinates point = new Coordinates(12.9716, 77.5946);
        assertThat(calculator.haversineKm(point, point)).isEqualTo(0.0);
    }

    @Test
    void haversineDistanceMatchesKnownCityPair() {
        // Bengaluru (12.9716, 77.5946) to Mysuru (12.2958, 76.6394) is ~128 km straight line.
        Coordinates bengaluru = new Coordinates(12.9716, 77.5946);
        Coordinates mysuru = new Coordinates(12.2958, 76.6394);
        assertThat(calculator.haversineKm(bengaluru, mysuru)).isCloseTo(128.0, within(2.0));
    }

    @Test
    void prePickupWithoutRiderUsesRestaurantToCustomer() {
        Coordinates restaurant = new Coordinates(12.9716, 77.5946);
        Coordinates customer = new Coordinates(12.9941, 77.5946); // ~2.5 km north

        EtaEstimate estimate = calculator.estimate(OrderStatus.READY, restaurant, customer, null);

        assertThat(estimate.distanceKm()).isCloseTo(2.5, within(0.05));
        assertThat(estimate.etaSeconds()).isCloseTo(360, within(10));
        assertThat(estimate.etaMinutes()).isCloseTo(6.0, within(0.2));
    }

    @Test
    void prePickupWithRiderAddsRiderToRestaurantLeg() {
        Coordinates rider = new Coordinates(12.9491, 77.5946);      // ~2.5 km south of restaurant
        Coordinates restaurant = new Coordinates(12.9716, 77.5946);
        Coordinates customer = new Coordinates(12.9941, 77.5946);   // ~2.5 km north of restaurant

        EtaEstimate estimate = calculator.estimate(OrderStatus.READY, restaurant, customer, rider);

        assertThat(estimate.distanceKm()).isCloseTo(5.0, within(0.1));
        assertThat(estimate.etaSeconds()).isCloseTo(720, within(20));
        assertThat(estimate.etaMinutes()).isCloseTo(12.0, within(0.3));
    }

    @Test
    void pickedUpUsesRiderToCustomerDirectly() {
        Coordinates restaurant = new Coordinates(12.9000, 77.5946); // far away, already left
        Coordinates rider = new Coordinates(12.9828, 77.5946);      // ~1.25 km from customer
        Coordinates customer = new Coordinates(12.9941, 77.5946);

        EtaEstimate estimate = calculator.estimate(OrderStatus.PICKED_UP, restaurant, customer, rider);

        assertThat(estimate.distanceKm()).isCloseTo(1.25, within(0.05));
        assertThat(estimate.etaSeconds()).isCloseTo(180, within(10));
        assertThat(estimate.etaMinutes()).isCloseTo(3.0, within(0.2));
    }

    @Test
    void pickedUpWithoutRiderFallsBackToRestaurantToCustomer() {
        Coordinates restaurant = new Coordinates(12.9716, 77.5946);
        Coordinates customer = new Coordinates(12.9941, 77.5946);

        EtaEstimate estimate = calculator.estimate(OrderStatus.PICKED_UP, restaurant, customer, null);

        assertThat(estimate.distanceKm()).isCloseTo(2.5, within(0.05));
        assertThat(estimate.etaSeconds()).isGreaterThan(0);
    }

    @Test
    void terminalStatusesAndZeroDistanceReturnZeroEta() {
        Coordinates point = new Coordinates(12.9716, 77.5946);
        Coordinates other = new Coordinates(12.9941, 77.5946);

        assertThat(calculator.estimate(OrderStatus.DELIVERED, point, other, point))
                .isEqualTo(new EtaEstimate(0.0, 0, 0.0));
        assertThat(calculator.estimate(OrderStatus.CANCELLED, point, other, point))
                .isEqualTo(new EtaEstimate(0.0, 0, 0.0));
        assertThat(calculator.estimate(OrderStatus.PICKED_UP, point, point, point))
                .isEqualTo(new EtaEstimate(0.0, 0, 0.0));
    }
}
