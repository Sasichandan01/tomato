package com.tomato.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.security.AuthenticatedUser;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;

class OrderStateMachineTest {

    private OrderStateMachine stateMachine;
    private UUID customerId;
    private UUID restaurantId;
    private UUID riderId;
    private AuthenticatedUser customer;
    private AuthenticatedUser otherCustomer;
    private AuthenticatedUser restaurant;
    private AuthenticatedUser otherRestaurant;
    private AuthenticatedUser rider;
    private AuthenticatedUser otherRider;
    private AuthenticatedUser admin;

    @BeforeEach
    void setUp() {
        stateMachine = new OrderStateMachine();
        customerId = UUID.randomUUID();
        restaurantId = UUID.randomUUID();
        riderId = UUID.randomUUID();
        customer = new AuthenticatedUser(customerId, Role.CUSTOMER);
        otherCustomer = new AuthenticatedUser(UUID.randomUUID(), Role.CUSTOMER);
        restaurant = new AuthenticatedUser(restaurantId, Role.RESTAURANT);
        otherRestaurant = new AuthenticatedUser(UUID.randomUUID(), Role.RESTAURANT);
        rider = new AuthenticatedUser(riderId, Role.RIDER);
        otherRider = new AuthenticatedUser(UUID.randomUUID(), Role.RIDER);
        admin = new AuthenticatedUser(UUID.randomUUID(), Role.ADMIN);
    }

    @Test
    void happyPathTransitionsSucceedForAuthorizedActors() {
        Order order = newOrder(OrderStatus.PLACED, true, true);

        assertDoesNotThrow(() -> stateMachine.validateTransition(order, OrderStatus.ACCEPTED, restaurant));
        order.applyStatus(OrderStatus.ACCEPTED, Instant.now());

        assertDoesNotThrow(() -> stateMachine.validateTransition(order, OrderStatus.READY, restaurant));
        order.applyStatus(OrderStatus.READY, Instant.now());

        assertDoesNotThrow(() -> stateMachine.validateTransition(order, OrderStatus.PICKED_UP, rider));
        order.applyStatus(OrderStatus.PICKED_UP, Instant.now());

        assertDoesNotThrow(() -> stateMachine.validateTransition(order, OrderStatus.DELIVERED, rider));
    }

    @Test
    void adminCanPerformEveryHappyPathTransitionWhenPaid() {
        Order order = newOrder(OrderStatus.PLACED, true, false);

        assertDoesNotThrow(() -> stateMachine.validateTransition(order, OrderStatus.ACCEPTED, admin));
        order.applyStatus(OrderStatus.ACCEPTED, Instant.now());

        assertDoesNotThrow(() -> stateMachine.validateTransition(order, OrderStatus.READY, admin));
        order.applyStatus(OrderStatus.READY, Instant.now());

        assertDoesNotThrow(() -> stateMachine.validateTransition(order, OrderStatus.PICKED_UP, admin));
        order.applyStatus(OrderStatus.PICKED_UP, Instant.now());

        assertDoesNotThrow(() -> stateMachine.validateTransition(order, OrderStatus.DELIVERED, admin));
    }

    @Test
    void unpaidOrderCannotBeAccepted() {
        Order order = newOrder(OrderStatus.PLACED, false, false);

        assertStatus(HttpStatus.CONFLICT,
                () -> stateMachine.validateTransition(order, OrderStatus.ACCEPTED, restaurant));
        assertStatus(HttpStatus.CONFLICT,
                () -> stateMachine.validateTransition(order, OrderStatus.ACCEPTED, admin));
    }

    @Test
    void wrongActorGets403OnValidForwardTransition() {
        Order placedPaid = newOrder(OrderStatus.PLACED, true, false);
        assertStatus(HttpStatus.FORBIDDEN,
                () -> stateMachine.validateTransition(placedPaid, OrderStatus.ACCEPTED, otherRestaurant));
        assertStatus(HttpStatus.FORBIDDEN,
                () -> stateMachine.validateTransition(placedPaid, OrderStatus.ACCEPTED, customer));
        assertStatus(HttpStatus.FORBIDDEN,
                () -> stateMachine.validateTransition(placedPaid, OrderStatus.ACCEPTED, rider));

        Order accepted = newOrder(OrderStatus.ACCEPTED, true, false);
        assertStatus(HttpStatus.FORBIDDEN,
                () -> stateMachine.validateTransition(accepted, OrderStatus.READY, otherRestaurant));

        Order readyUnassigned = newOrder(OrderStatus.READY, true, false);
        assertStatus(HttpStatus.FORBIDDEN,
                () -> stateMachine.validateTransition(readyUnassigned, OrderStatus.PICKED_UP, rider));

        Order readyAssigned = newOrder(OrderStatus.READY, true, true);
        assertStatus(HttpStatus.FORBIDDEN,
                () -> stateMachine.validateTransition(readyAssigned, OrderStatus.PICKED_UP, otherRider));
        assertStatus(HttpStatus.FORBIDDEN,
                () -> stateMachine.validateTransition(readyAssigned, OrderStatus.PICKED_UP, restaurant));

        Order pickedUp = newOrder(OrderStatus.PICKED_UP, true, true);
        assertStatus(HttpStatus.FORBIDDEN,
                () -> stateMachine.validateTransition(pickedUp, OrderStatus.DELIVERED, otherRider));
    }

    @Test
    void illegalForwardOrBackwardTransitionsReturn409() {
        assertStatus(HttpStatus.CONFLICT,
                () -> stateMachine.validateTransition(newOrder(OrderStatus.PLACED, true, true), OrderStatus.READY, admin));
        assertStatus(HttpStatus.CONFLICT,
                () -> stateMachine.validateTransition(newOrder(OrderStatus.PLACED, true, true), OrderStatus.DELIVERED, admin));
        assertStatus(HttpStatus.CONFLICT,
                () -> stateMachine.validateTransition(newOrder(OrderStatus.ACCEPTED, true, true), OrderStatus.PLACED, admin));
        assertStatus(HttpStatus.CONFLICT,
                () -> stateMachine.validateTransition(newOrder(OrderStatus.READY, true, true), OrderStatus.ACCEPTED, admin));
        assertStatus(HttpStatus.CONFLICT,
                () -> stateMachine.validateTransition(newOrder(OrderStatus.DELIVERED, true, true), OrderStatus.ACCEPTED, admin));
        assertStatus(HttpStatus.CONFLICT,
                () -> stateMachine.validateTransition(newOrder(OrderStatus.CANCELLED, true, true), OrderStatus.ACCEPTED, admin));
    }

    @Test
    void customerCanOnlyCancelOwnOrderInPlacedStatus() {
        Order placed = newOrder(OrderStatus.PLACED, false, false);
        assertDoesNotThrow(() -> stateMachine.validateTransition(placed, OrderStatus.CANCELLED, customer));
        assertStatus(HttpStatus.FORBIDDEN,
                () -> stateMachine.validateTransition(placed, OrderStatus.CANCELLED, otherCustomer));

        for (OrderStatus status : new OrderStatus[] {
            OrderStatus.ACCEPTED, OrderStatus.READY, OrderStatus.PICKED_UP, OrderStatus.DELIVERED, OrderStatus.CANCELLED
        }) {
            assertStatus(HttpStatus.CONFLICT,
                    () -> stateMachine.validateTransition(newOrder(status, true, true), OrderStatus.CANCELLED, customer));
        }
    }

    @Test
    void restaurantCanOnlyCancelOwnOrderInPlacedOrAcceptedStatus() {
        assertDoesNotThrow(() -> stateMachine.validateTransition(
                newOrder(OrderStatus.PLACED, false, false), OrderStatus.CANCELLED, restaurant));
        assertDoesNotThrow(() -> stateMachine.validateTransition(
                newOrder(OrderStatus.ACCEPTED, true, false), OrderStatus.CANCELLED, restaurant));

        assertStatus(HttpStatus.FORBIDDEN,
                () -> stateMachine.validateTransition(
                        newOrder(OrderStatus.PLACED, false, false), OrderStatus.CANCELLED, otherRestaurant));

        for (OrderStatus status : new OrderStatus[] {
            OrderStatus.READY, OrderStatus.PICKED_UP, OrderStatus.DELIVERED, OrderStatus.CANCELLED
        }) {
            assertStatus(HttpStatus.CONFLICT,
                    () -> stateMachine.validateTransition(newOrder(status, true, true), OrderStatus.CANCELLED, restaurant));
        }
    }

    @Test
    void adminCanOnlyCancelBeforePickedUp() {
        for (OrderStatus status : new OrderStatus[] {OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY}) {
            assertDoesNotThrow(() -> stateMachine.validateTransition(
                    newOrder(status, true, true), OrderStatus.CANCELLED, admin));
        }
        for (OrderStatus status : new OrderStatus[] {
            OrderStatus.PICKED_UP, OrderStatus.DELIVERED, OrderStatus.CANCELLED
        }) {
            assertStatus(HttpStatus.CONFLICT,
                    () -> stateMachine.validateTransition(newOrder(status, true, true), OrderStatus.CANCELLED, admin));
        }
    }

    @ParameterizedTest
    @EnumSource(OrderStatus.class)
    void riderCannotCancelInAnyStatus(OrderStatus status) {
        assertStatus(HttpStatus.FORBIDDEN,
                () -> stateMachine.validateTransition(newOrder(status, true, true), OrderStatus.CANCELLED, rider));
    }

    private Order newOrder(OrderStatus status, boolean paid, boolean assignRider) {
        Order order = new Order(
                UUID.randomUUID(),
                customerId,
                restaurantId,
                new BigDecimal("250.00"),
                12.9716,
                77.5946,
                "key-1",
                "a".repeat(64),
                Instant.now());
        if (paid) {
            order.markPaid();
        }
        if (assignRider) {
            order.assignRider(riderId);
        }
        order.applyStatus(status, Instant.now());
        return order;
    }

    private void assertStatus(HttpStatus expected, Runnable action) {
        ApiException ex = assertThrows(ApiException.class, action::run);
        assertEquals(expected, ex.getStatus());
    }
}
