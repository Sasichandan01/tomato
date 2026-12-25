package com.tomato.service;

import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.security.AuthenticatedUser;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Centralizes order lifecycle transitions and role rules:
 * happy path {@code PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED},
 * requiring {@code PAID} before {@code ACCEPTED}, plus role-specific cancellation cutoffs.
 */
@Component
public class OrderStateMachine {

    public void validateTransition(Order order, OrderStatus targetStatus, AuthenticatedUser actor) {
        OrderStatus currentStatus = order.getStatus();

        if (targetStatus == OrderStatus.CANCELLED) {
            validateCancellation(order, currentStatus, actor);
            return;
        }

        if (nextHappyPathStatus(currentStatus) != targetStatus) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "Illegal transition from " + currentStatus + " to " + targetStatus);
        }

        switch (targetStatus) {
            case ACCEPTED -> {
                requireRestaurantOrAdmin(order, actor);
                if (order.getPaymentStatus() != PaymentStatus.PAID) {
                    throw new ApiException(HttpStatus.CONFLICT, "Order cannot be accepted before payment");
                }
            }
            case READY -> requireRestaurantOrAdmin(order, actor);
            case PICKED_UP, DELIVERED -> requireAssignedRiderOrAdmin(order, actor);
            default -> throw new ApiException(
                    HttpStatus.CONFLICT,
                    "Illegal transition from " + currentStatus + " to " + targetStatus);
        }
    }

    private OrderStatus nextHappyPathStatus(OrderStatus current) {
        return switch (current) {
            case PLACED -> OrderStatus.ACCEPTED;
            case ACCEPTED -> OrderStatus.READY;
            case READY -> OrderStatus.PICKED_UP;
            case PICKED_UP -> OrderStatus.DELIVERED;
            case DELIVERED, CANCELLED -> null;
        };
    }

    private void validateCancellation(Order order, OrderStatus currentStatus, AuthenticatedUser actor) {
        Role role = actor.role();
        switch (role) {
            case CUSTOMER -> {
                if (!order.getCustomerId().equals(actor.id())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "You do not own this order");
                }
                if (currentStatus != OrderStatus.PLACED) {
                    throw new ApiException(
                            HttpStatus.CONFLICT,
                            "Customer can only cancel orders in PLACED status");
                }
            }
            case RESTAURANT -> {
                if (!order.getRestaurantId().equals(actor.id())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "You do not own this restaurant's order");
                }
                if (currentStatus != OrderStatus.PLACED && currentStatus != OrderStatus.ACCEPTED) {
                    throw new ApiException(
                            HttpStatus.CONFLICT,
                            "Restaurant can only cancel orders in PLACED or ACCEPTED status");
                }
            }
            case ADMIN -> {
                if (currentStatus != OrderStatus.PLACED
                        && currentStatus != OrderStatus.ACCEPTED
                        && currentStatus != OrderStatus.READY) {
                    throw new ApiException(
                            HttpStatus.CONFLICT,
                            "Admin can only cancel orders before PICKED_UP");
                }
            }
            case RIDER -> throw new ApiException(HttpStatus.FORBIDDEN, "Riders cannot cancel orders");
        }
    }

    private void requireRestaurantOrAdmin(Order order, AuthenticatedUser actor) {
        if (actor.role() == Role.ADMIN) {
            return;
        }
        if (actor.role() == Role.RESTAURANT && order.getRestaurantId().equals(actor.id())) {
            return;
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "Only the owning restaurant or admin can perform this transition");
    }

    private void requireAssignedRiderOrAdmin(Order order, AuthenticatedUser actor) {
        if (actor.role() == Role.ADMIN) {
            return;
        }
        if (actor.role() == Role.RIDER
                && order.getRiderId() != null
                && order.getRiderId().equals(actor.id())) {
            return;
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "Only the assigned rider or admin can perform this transition");
    }
}
