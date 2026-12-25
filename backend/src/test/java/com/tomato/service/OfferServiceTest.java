package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tomato.dto.AcceptOfferResponse;
import com.tomato.dto.RiderOffersResponse;
import com.tomato.entity.DeliveryOffer;
import com.tomato.entity.DeliveryOfferStatus;
import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.Restaurant;
import com.tomato.entity.Rider;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.repository.DeliveryOfferRepository;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import com.tomato.repository.RiderRepository;
import com.tomato.security.AuthenticatedUser;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class OfferServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-23T18:00:00Z");

    private DeliveryOfferRepository deliveryOfferRepository;
    private OrderRepository orderRepository;
    private RiderRepository riderRepository;
    private RestaurantRepository restaurantRepository;
    private RouteBatchingService routeBatchingService;
    private OfferService offerService;

    @BeforeEach
    void setUp() {
        deliveryOfferRepository = mock(DeliveryOfferRepository.class);
        orderRepository = mock(OrderRepository.class);
        riderRepository = mock(RiderRepository.class);
        restaurantRepository = mock(RestaurantRepository.class);
        routeBatchingService = mock(RouteBatchingService.class);
        offerService = new OfferService(
                deliveryOfferRepository,
                orderRepository,
                riderRepository,
                restaurantRepository,
                routeBatchingService,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void getPendingOffersRejectsOtherRider() {
        UUID targetRiderId = UUID.randomUUID();
        AuthenticatedUser otherRider = new AuthenticatedUser(UUID.randomUUID(), Role.RIDER);

        assertThatThrownBy(() -> offerService.getPendingOffers(targetRiderId, otherRider))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void getPendingOffersReturnsActiveOffersForOwningRider() {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        DeliveryOffer offer = new DeliveryOffer(
                offerId, orderId, riderId, DeliveryOfferStatus.PENDING, NOW.plusSeconds(30), NOW);

        when(deliveryOfferRepository.findActivePendingOffersByRider(riderId, NOW)).thenReturn(List.of(offer));

        RiderOffersResponse response = offerService.getPendingOffers(riderId, new AuthenticatedUser(riderId, Role.RIDER));

        assertThat(response.offers()).hasSize(1);
        assertThat(response.offers().getFirst().offerId()).isEqualTo(offerId);
        assertThat(response.offers().getFirst().orderId()).isEqualTo(orderId);
    }

    @Test
    void getPendingOffersReturns404ForAdminWhenRiderNotFound() {
        UUID missingRiderId = UUID.randomUUID();
        AuthenticatedUser admin = new AuthenticatedUser(UUID.randomUUID(), Role.ADMIN);
        when(riderRepository.existsById(missingRiderId)).thenReturn(false);

        assertThatThrownBy(() -> offerService.getPendingOffers(missingRiderId, admin))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(apiEx.getMessage()).isEqualTo("Rider not found");
                });
        verify(deliveryOfferRepository, never()).findActivePendingOffersByRider(any(), any());
    }

    @Test
    void acceptOfferReturns404ForAdminWhenRiderNotFound() {
        UUID missingRiderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        AuthenticatedUser admin = new AuthenticatedUser(UUID.randomUUID(), Role.ADMIN);
        when(riderRepository.existsById(missingRiderId)).thenReturn(false);

        assertThatThrownBy(() -> offerService.acceptOffer(missingRiderId, offerId, admin))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(apiEx.getMessage()).isEqualTo("Rider not found");
                });
        verify(deliveryOfferRepository, never()).findById(any());
    }

    @Test
    void acceptOfferRejectsOfferBelongingToAnotherRider() {
        UUID riderA = UUID.randomUUID();
        UUID riderB = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        DeliveryOffer offer = new DeliveryOffer(
                offerId, UUID.randomUUID(), riderB, DeliveryOfferStatus.PENDING, NOW.plusSeconds(30), NOW);

        when(deliveryOfferRepository.findById(offerId)).thenReturn(Optional.of(offer));

        assertThatThrownBy(() -> offerService.acceptOffer(riderA, offerId, new AuthenticatedUser(riderA, Role.RIDER)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);
        verify(riderRepository, never()).findByIdForUpdate(any());
    }

    @Test
    void acceptOfferReturns409WhenExpiredOrAlreadyResponded() {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        DeliveryOffer offer = new DeliveryOffer(
                offerId, orderId, riderId, DeliveryOfferStatus.PENDING, NOW.minusSeconds(1), NOW.minusSeconds(31));

        when(deliveryOfferRepository.findById(offerId)).thenReturn(Optional.of(offer));
        when(riderRepository.findByIdForUpdate(riderId)).thenReturn(Optional.of(new Rider(riderId, 2, NOW)));
        when(deliveryOfferRepository.acceptOfferIfPending(offerId, riderId, NOW)).thenReturn(0);

        assertThatThrownBy(() -> offerService.acceptOffer(riderId, offerId, new AuthenticatedUser(riderId, Role.RIDER)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);
        verify(orderRepository, never()).assignRiderIfReady(any(), any());
    }

    @Test
    void acceptOfferReturns409WhenCapacityExceeded() {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        DeliveryOffer offer = new DeliveryOffer(
                offerId, orderId, riderId, DeliveryOfferStatus.PENDING, NOW.plusSeconds(30), NOW);

        when(deliveryOfferRepository.findById(offerId)).thenReturn(Optional.of(offer));
        when(riderRepository.findByIdForUpdate(riderId)).thenReturn(Optional.of(new Rider(riderId, 1, NOW)));
        when(deliveryOfferRepository.acceptOfferIfPending(offerId, riderId, NOW)).thenReturn(1);
        when(orderRepository.assignRiderIfReady(orderId, riderId)).thenReturn(1);
        when(orderRepository.countActiveOrdersByRiderId(riderId)).thenReturn(2L);

        assertThatThrownBy(() -> offerService.acceptOffer(riderId, offerId, new AuthenticatedUser(riderId, Role.RIDER)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void acceptOfferSucceedsWhenWithinCapacityAndOrderReady() {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        DeliveryOffer offer = new DeliveryOffer(
                offerId, orderId, riderId, DeliveryOfferStatus.PENDING, NOW.plusSeconds(30), NOW);

        when(deliveryOfferRepository.findById(offerId)).thenReturn(Optional.of(offer));
        when(riderRepository.findByIdForUpdate(riderId)).thenReturn(Optional.of(new Rider(riderId, 2, NOW)));
        when(deliveryOfferRepository.acceptOfferIfPending(eq(offerId), eq(riderId), eq(NOW))).thenReturn(1);
        when(orderRepository.assignRiderIfReady(orderId, riderId)).thenReturn(1);
        when(orderRepository.countActiveOrdersByRiderId(riderId)).thenReturn(1L);

        AcceptOfferResponse response = offerService.acceptOffer(
                riderId, offerId, new AuthenticatedUser(riderId, Role.RIDER));

        assertThat(response.offerId()).isEqualTo(offerId);
        assertThat(response.orderId()).isEqualTo(orderId);
        assertThat(response.riderId()).isEqualTo(riderId);
        assertThat(response.status()).isEqualTo(DeliveryOfferStatus.ACCEPTED);
    }

    @Test
    void acceptOfferAssignsSharedBatchIdWhenSecondOrderIsCompatible() {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID order1Id = UUID.randomUUID();
        UUID order2Id = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        Rider rider = new Rider(riderId, 2, NOW);
        DeliveryOffer offer = new DeliveryOffer(
                offerId, order2Id, riderId, DeliveryOfferStatus.PENDING, NOW.plusSeconds(30), NOW);
        Order order1 = new Order(
                order1Id, UUID.randomUUID(), restaurantId, new BigDecimal("200.00"),
                12.98, 77.60, "k1", "h1", NOW);
        order1.applyStatus(OrderStatus.READY, NOW);
        Order order2 = new Order(
                order2Id, UUID.randomUUID(), restaurantId, new BigDecimal("250.00"),
                12.981, 77.601, "k2", "h2", NOW);
        order2.applyStatus(OrderStatus.READY, NOW);
        Restaurant restaurant = new Restaurant(restaurantId, "Test Kitchen", 12.9716, 77.5946);

        when(deliveryOfferRepository.findById(offerId)).thenReturn(Optional.of(offer));
        when(riderRepository.findByIdForUpdate(riderId)).thenReturn(Optional.of(rider));
        when(deliveryOfferRepository.acceptOfferIfPending(offerId, riderId, NOW)).thenReturn(1);
        when(orderRepository.assignRiderIfReady(order2Id, riderId)).thenReturn(1);
        when(orderRepository.countActiveOrdersByRiderId(riderId)).thenReturn(2L);
        when(orderRepository.findById(order2Id)).thenReturn(Optional.of(order2));
        when(restaurantRepository.findById(restaurantId)).thenReturn(Optional.of(restaurant));
        when(routeBatchingService.findCompatiblePartnerForAccept(order2, restaurant, rider))
                .thenReturn(Optional.of(order1));

        offerService.acceptOffer(riderId, offerId, new AuthenticatedUser(riderId, Role.RIDER));

        verify(orderRepository).assignBatchToOrders(eq(List.of(order1Id, order2Id)), eq(riderId), any(UUID.class));
    }

    @Test
    void acceptOfferDoesNotAssignBatchWhenSecondOrderIsIncompatible() {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID order2Id = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        Rider rider = new Rider(riderId, 2, NOW);
        DeliveryOffer offer = new DeliveryOffer(
                offerId, order2Id, riderId, DeliveryOfferStatus.PENDING, NOW.plusSeconds(30), NOW);
        Order order2 = new Order(
                order2Id, UUID.randomUUID(), restaurantId, new BigDecimal("250.00"),
                12.981, 77.601, "k2", "h2", NOW);
        order2.applyStatus(OrderStatus.READY, NOW);
        Restaurant restaurant = new Restaurant(restaurantId, "Test Kitchen", 12.9716, 77.5946);

        when(deliveryOfferRepository.findById(offerId)).thenReturn(Optional.of(offer));
        when(riderRepository.findByIdForUpdate(riderId)).thenReturn(Optional.of(rider));
        when(deliveryOfferRepository.acceptOfferIfPending(offerId, riderId, NOW)).thenReturn(1);
        when(orderRepository.assignRiderIfReady(order2Id, riderId)).thenReturn(1);
        when(orderRepository.countActiveOrdersByRiderId(riderId)).thenReturn(2L);
        when(orderRepository.findById(order2Id)).thenReturn(Optional.of(order2));
        when(restaurantRepository.findById(restaurantId)).thenReturn(Optional.of(restaurant));
        when(routeBatchingService.findCompatiblePartnerForAccept(order2, restaurant, rider))
                .thenReturn(Optional.empty());

        offerService.acceptOffer(riderId, offerId, new AuthenticatedUser(riderId, Role.RIDER));

        verify(orderRepository, never()).assignBatchToOrders(any(), any(), any());
    }
}
