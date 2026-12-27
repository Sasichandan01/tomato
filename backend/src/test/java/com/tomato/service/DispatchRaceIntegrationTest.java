package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.dto.Coordinates;
import com.tomato.dto.CreateOrderRequest;
import com.tomato.dto.CreateOrderResult;
import com.tomato.dto.OrderItemRequest;
import com.tomato.entity.DeliveryOffer;
import com.tomato.entity.DeliveryOfferStatus;
import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.Restaurant;
import com.tomato.entity.Rider;
import com.tomato.entity.Role;
import com.tomato.entity.User;
import com.tomato.exception.ApiException;
import com.tomato.repository.DeliveryOfferRepository;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import com.tomato.repository.RiderRepository;
import com.tomato.repository.UserRepository;
import com.tomato.security.AuthenticatedUser;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = {
    "app.dispatch.enabled=false",
    "app.jwt.secret=this-is-a-test-secret-key-at-least-32-bytes",
    "app.payment.webhook-secret=test-webhook-secret",
    "app.rider.default-search-radius-km=5",
    "app.dispatch.offer-ttl-seconds=30"
})
@Testcontainers(disabledWithoutDocker = true)
class DispatchRaceIntegrationTest {

    private static final double BASE_LAT = 12.9716;
    private static final double BASE_LNG = 77.5946;

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RestaurantRepository restaurantRepository;

    @Autowired
    private RiderRepository riderRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OrderService orderService;

    @Autowired
    private DeliveryOfferRepository deliveryOfferRepository;

    @Autowired
    private RiderLocationService riderLocationService;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private DispatchQueuePublisher dispatchQueuePublisher;

    @Autowired
    private OfferService offerService;

    @Autowired
    private OfferExpiryService offerExpiryService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanState() {
        jdbcTemplate.execute("TRUNCATE TABLE delivery_offers, order_items, payment_events, orders, riders, restaurants, users CASCADE");
        redisTemplate.delete(List.of(
                RiderLocationService.GEO_KEY,
                RiderLocationService.LAST_SEEN_KEY,
                "dispatch:orders"));
    }

    @Test
    void parallelDispatchCreatesAtMostOnePendingOfferPerOrder() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createRestaurant(BASE_LAT, BASE_LNG);
        UUID riderA = createRider(2, BASE_LAT, BASE_LNG);
        UUID riderB = createRider(2, BASE_LAT + 0.001, BASE_LNG);
        UUID orderId = createReadyOrder(customerId, restaurantId);

        int threads = 8;
        AtomicInteger createdCount = new AtomicInteger();
        runConcurrently(threads, () -> {
            Optional<DeliveryOffer> offer = dispatchService.dispatchOrder(orderId);
            if (offer.isPresent()) {
                createdCount.incrementAndGet();
            }
            return null;
        });

        Integer pendingInDb = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM delivery_offers WHERE order_id = ? AND status = 'PENDING'",
                Integer.class,
                orderId);

        assertThat(createdCount.get()).isEqualTo(1);
        assertThat(pendingInDb).isEqualTo(1);
        assertThat(deliveryOfferRepository.findAll())
                .singleElement()
                .satisfies(offer -> assertThat(offer.getRiderId()).isIn(riderA, riderB));
    }

    @Test
    void parallelAcceptsForSameOrderAllowExactlyOneWinner() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createRestaurant(BASE_LAT, BASE_LNG);
        UUID riderId = createRider(2, BASE_LAT, BASE_LNG);
        UUID orderId = createReadyOrder(customerId, restaurantId);
        DeliveryOffer offer = dispatchService.dispatchOrder(orderId).orElseThrow();

        int threads = 8;
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        AuthenticatedUser riderActor = new AuthenticatedUser(riderId, Role.RIDER);

        runConcurrently(threads, () -> {
            try {
                offerService.acceptOffer(riderId, offer.getId(), riderActor);
                successes.incrementAndGet();
            } catch (ApiException ex) {
                if (ex.getStatus() == HttpStatus.CONFLICT) {
                    conflicts.incrementAndGet();
                } else {
                    throw ex;
                }
            }
            return null;
        });

        Order updatedOrder = orderRepository.findById(orderId).orElseThrow();
        DeliveryOffer updatedOffer = deliveryOfferRepository.findById(offer.getId()).orElseThrow();

        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(threads - 1);
        assertThat(updatedOrder.getRiderId()).isEqualTo(riderId);
        assertThat(updatedOffer.getStatus()).isEqualTo(DeliveryOfferStatus.ACCEPTED);
    }

    @Test
    void parallelAcceptsNeverExceedRiderCapacity() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createRestaurant(BASE_LAT, BASE_LNG);
        UUID riderId = createRider(1, BASE_LAT, BASE_LNG);
        UUID order1 = createReadyOrder(customerId, restaurantId);
        UUID order2 = createReadyOrder(customerId, restaurantId);

        Instant now = Instant.now();
        DeliveryOffer offer1 = deliveryOfferRepository.saveAndFlush(new DeliveryOffer(
                UUID.randomUUID(), order1, riderId, DeliveryOfferStatus.PENDING, now.plusSeconds(30), now));
        DeliveryOffer offer2 = deliveryOfferRepository.saveAndFlush(new DeliveryOffer(
                UUID.randomUUID(), order2, riderId, DeliveryOfferStatus.PENDING, now.plusSeconds(30), now));

        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        AuthenticatedUser riderActor = new AuthenticatedUser(riderId, Role.RIDER);

        runConcurrently(List.of(
                acceptTask(riderId, offer1.getId(), riderActor, successes, conflicts),
                acceptTask(riderId, offer2.getId(), riderActor, successes, conflicts)));

        long activeOrders = orderRepository.countActiveOrdersByRiderId(riderId);
        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(1);
        assertThat(activeOrders).isEqualTo(1);
    }

    @Test
    void acceptAfterExpiryReturns409AndSchedulerRedispatchesToNextNearestRider() {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createRestaurant(BASE_LAT, BASE_LNG);
        UUID nearRider = createRider(2, BASE_LAT + 0.0005, BASE_LNG);
        UUID secondRider = createRider(2, BASE_LAT + 0.005, BASE_LNG);
        UUID orderId = createReadyOrder(customerId, restaurantId);

        DeliveryOffer firstOffer = dispatchService.dispatchOrder(orderId).orElseThrow();
        assertThat(firstOffer.getRiderId()).isEqualTo(nearRider);

        // Simulate offer expiry past the 30 s window.
        jdbcTemplate.update(
                "UPDATE delivery_offers SET expires_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(5)),
                firstOffer.getId());

        assertThatThrownBy(() -> offerService.acceptOffer(
                        nearRider, firstOffer.getId(), new AuthenticatedUser(nearRider, Role.RIDER)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(orderRepository.findById(orderId).orElseThrow().getRiderId()).isNull();

        List<UUID> expiredOrderIds = offerExpiryService.expireOverdueOffers();
        assertThat(expiredOrderIds).containsExactly(orderId);
        assertThat(deliveryOfferRepository.findById(firstOffer.getId()).orElseThrow().getStatus())
                .isEqualTo(DeliveryOfferStatus.EXPIRED);

        DeliveryOffer secondOffer = dispatchService.dispatchOrder(orderId).orElseThrow();
        assertThat(secondOffer.getRiderId()).isEqualTo(secondRider);
        assertThat(secondOffer.getStatus()).isEqualTo(DeliveryOfferStatus.PENDING);
    }

    @Test
    void redisStreamWorkerConsumesEnqueuedOrderAndCreatesOffer() {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createRestaurant(BASE_LAT, BASE_LNG);
        UUID riderId = createRider(2, BASE_LAT, BASE_LNG);
        UUID orderId = createReadyOrder(customerId, restaurantId);

        DispatchWorker worker = new DispatchWorker(
                redisTemplate, dispatchService, "dispatch:orders", "dispatch-workers", 10);

        // Poll once before anything is queued to verify MKSTREAM group initialization on an empty Redis.
        worker.pollStream();

        dispatchQueuePublisher.enqueue(orderId);
        worker.pollStream();

        List<DeliveryOffer> offers = deliveryOfferRepository.findActivePendingOffersByRider(riderId, Instant.now());
        assertThat(offers).singleElement().satisfies(offer -> {
            assertThat(offer.getOrderId()).isEqualTo(orderId);
            assertThat(offer.getRiderId()).isEqualTo(riderId);
        });
    }

    @Test
    void cancelsStaleOffersForCancelledOrdersAndFindsUnassignedReadyOrders() {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createRestaurant(BASE_LAT, BASE_LNG);
        UUID riderId = createRider(2, BASE_LAT, BASE_LNG);
        UUID cancelledOrderId = createReadyOrder(customerId, restaurantId);
        UUID waitingOrderId = createReadyOrder(customerId, restaurantId);

        DeliveryOffer staleOffer = dispatchService.dispatchOrder(cancelledOrderId).orElseThrow();
        jdbcTemplate.update(
                "UPDATE orders SET status = 'CANCELLED', cancelled_at = ? WHERE id = ?",
                Timestamp.from(Instant.now()),
                cancelledOrderId);

        int cancelledCount = offerExpiryService.cancelStaleOffersForNonReadyOrders();
        assertThat(cancelledCount).isEqualTo(1);
        assertThat(deliveryOfferRepository.findById(staleOffer.getId()).orElseThrow().getStatus())
                .isEqualTo(DeliveryOfferStatus.CANCELLED);

        List<UUID> requeueIds = offerExpiryService.findUnassignedReadyOrderIds(10);
        assertThat(requeueIds).containsExactly(waitingOrderId);
        assertThat(riderId).isNotNull();
    }

    @Test
    void dispatchPrefersBatchableRiderAndAcceptSharesBatchId() {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restA = createRestaurant(BASE_LAT, BASE_LNG);
        UUID restB = createRestaurant(BASE_LAT + 0.001, BASE_LNG); // ~0.11 km from restA
        UUID closerIdleRider = createRider(2, BASE_LAT + 0.0005, BASE_LNG);
        UUID batchableRider = createRider(2, BASE_LAT + 0.004, BASE_LNG);

        UUID order1Id = createReadyOrder(customerId, restA, BASE_LAT + 0.01, BASE_LNG + 0.01);
        UUID order2Id = createReadyOrder(customerId, restB, BASE_LAT + 0.012, BASE_LNG + 0.011);

        // Manually assign order1 to batchableRider so they have 1 compatible active order.
        jdbcTemplate.update("UPDATE orders SET rider_id = ? WHERE id = ?", batchableRider, order1Id);

        DeliveryOffer offer = dispatchService.dispatchOrder(order2Id).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(batchableRider);
        assertThat(offer.getRiderId()).isNotEqualTo(closerIdleRider);

        offerService.acceptOffer(batchableRider, offer.getId(), new AuthenticatedUser(batchableRider, Role.RIDER));

        Order order1 = orderRepository.findById(order1Id).orElseThrow();
        Order order2 = orderRepository.findById(order2Id).orElseThrow();
        assertThat(order1.getBatchId()).isNotNull();
        assertThat(order2.getBatchId()).isEqualTo(order1.getBatchId());
        assertThat(orderRepository.countActiveOrdersByRiderId(batchableRider)).isEqualTo(2);
    }

    @Test
    void incompatibleOrderFallsBackToNearestIdleRiderAndStaysUnbatched() {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restA = createRestaurant(BASE_LAT, BASE_LNG);
        UUID closerIdleRider = createRider(2, BASE_LAT + 0.0005, BASE_LNG);
        UUID busyRider = createRider(2, BASE_LAT + 0.004, BASE_LNG);

        UUID order1Id = createReadyOrder(customerId, restA, BASE_LAT + 0.01, BASE_LNG + 0.01);
        UUID farOrderId = createReadyOrder(customerId, restA, BASE_LAT + 0.04, BASE_LNG + 0.01); // > 3 km dropoff gap
        jdbcTemplate.update("UPDATE orders SET rider_id = ? WHERE id = ?", busyRider, order1Id);

        DeliveryOffer offer = dispatchService.dispatchOrder(farOrderId).orElseThrow();
        assertThat(offer.getRiderId()).isEqualTo(closerIdleRider);

        offerService.acceptOffer(closerIdleRider, offer.getId(), new AuthenticatedUser(closerIdleRider, Role.RIDER));

        assertThat(orderRepository.findById(order1Id).orElseThrow().getBatchId()).isNull();
        assertThat(orderRepository.findById(farOrderId).orElseThrow().getBatchId()).isNull();
    }

    @Test
    void countUnassignedReadyOrdersNearScopesDemandToRadius() {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID nearRest = createRestaurant(BASE_LAT, BASE_LNG);
        UUID farRest = createRestaurant(BASE_LAT + 0.1, BASE_LNG); // ~11.1 km away

        createReadyOrder(customerId, nearRest);
        createReadyOrder(customerId, farRest);

        long within5Km = orderRepository.countUnassignedReadyOrdersNear(BASE_LAT, BASE_LNG, 5.0);
        long within20Km = orderRepository.countUnassignedReadyOrdersNear(BASE_LAT, BASE_LNG, 20.0);

        assertThat(within5Km).isEqualTo(1L);
        assertThat(within20Km).isEqualTo(2L);
    }

    @Test
    void enqueueAllPipelinesOrdersOntoRedisStreamForWorkerConsumption() {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restId = createRestaurant(BASE_LAT, BASE_LNG);
        UUID rider1 = createRider(2, BASE_LAT, BASE_LNG);
        UUID rider2 = createRider(2, BASE_LAT + 0.001, BASE_LNG);
        UUID order1 = createReadyOrder(customerId, restId);
        UUID order2 = createReadyOrder(customerId, restId);

        DispatchWorker worker = new DispatchWorker(
                redisTemplate, dispatchService, "dispatch:orders", "dispatch-workers", 10);
        worker.pollStream();

        dispatchQueuePublisher.enqueueAll(List.of(order1, order2));
        worker.pollStream();

        Instant now = Instant.now();
        List<DeliveryOffer> rider1Offers = deliveryOfferRepository.findActivePendingOffersByRider(rider1, now);
        List<DeliveryOffer> rider2Offers = deliveryOfferRepository.findActivePendingOffersByRider(rider2, now);
        assertThat(rider1Offers.size() + rider2Offers.size()).isEqualTo(2);
    }

    @Test
    void createOrderIdempotencyReplayFetchesLazyItemsWithoutOpenInView() {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restId = createRestaurant(BASE_LAT, BASE_LNG);
        AuthenticatedUser customer = new AuthenticatedUser(customerId, Role.CUSTOMER);

        CreateOrderRequest request = new CreateOrderRequest(
                restId,
                List.of(
                        new OrderItemRequest("Dosa", 2, new BigDecimal("80.00")),
                        new OrderItemRequest("Coffee", 1, new BigDecimal("40.00"))),
                new Coordinates(BASE_LAT + 0.01, BASE_LNG + 0.01));
        CreateOrderRequest reorderedRetry = new CreateOrderRequest(
                restId,
                List.of(
                        new OrderItemRequest("Coffee", 1, new BigDecimal("40.00")),
                        new OrderItemRequest("Dosa", 2, new BigDecimal("80.00"))),
                new Coordinates(BASE_LAT + 0.01, BASE_LNG + 0.01));

        CreateOrderResult created = orderService.createOrder(request, "idem-real-db", customer);
        CreateOrderResult replayed = orderService.createOrder(reorderedRetry, "idem-real-db", customer);

        assertThat(created.replayed()).isFalse();
        assertThat(replayed.replayed()).isTrue();
        assertThat(replayed.order().id()).isEqualTo(created.order().id());
        assertThat(replayed.order().items()).hasSize(2);
    }

    private Callable<Void> acceptTask(
            UUID riderId,
            UUID offerId,
            AuthenticatedUser actor,
            AtomicInteger successes,
            AtomicInteger conflicts) {
        return () -> {
            try {
                offerService.acceptOffer(riderId, offerId, actor);
                successes.incrementAndGet();
            } catch (ApiException ex) {
                if (ex.getStatus() == HttpStatus.CONFLICT) {
                    conflicts.incrementAndGet();
                } else {
                    throw ex;
                }
            }
            return null;
        };
    }

    private void runConcurrently(int threads, Callable<Void> task) throws Exception {
        List<Callable<Void>> tasks = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
            tasks.add(task);
        }
        runConcurrently(tasks);
    }

    private void runConcurrently(List<Callable<Void>> tasks) throws Exception {
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
        try {
            List<Future<Void>> futures = new ArrayList<>(tasks.size());
            for (Callable<Void> task : tasks) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return task.call();
                }));
            }
            ready.await();
            start.countDown();
            for (Future<Void> future : futures) {
                future.get();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private UUID createUser(Role role) {
        UUID id = UUID.randomUUID();
        String email = role.name().toLowerCase() + "-" + id + "@test.local";
        userRepository.saveAndFlush(new User(id, role, email, "Test " + role.name(), "hash", Instant.now()));
        return id;
    }

    private UUID createRestaurant(double lat, double lng) {
        UUID id = createUser(Role.RESTAURANT);
        restaurantRepository.saveAndFlush(new Restaurant(id, "Test Kitchen", lat, lng));
        return id;
    }

    private UUID createRider(int capacity, double lat, double lng) {
        UUID id = createUser(Role.RIDER);
        riderRepository.saveAndFlush(new Rider(id, capacity, Instant.now()));
        riderLocationService.updateLocation(id, lat, lng, new AuthenticatedUser(id, Role.RIDER));
        return id;
    }

    private UUID createReadyOrder(UUID customerId, UUID restaurantId) {
        return createReadyOrder(customerId, restaurantId, BASE_LAT + 0.01, BASE_LNG + 0.01);
    }

    private UUID createReadyOrder(UUID customerId, UUID restaurantId, double deliveryLat, double deliveryLng) {
        UUID orderId = UUID.randomUUID();
        Instant now = Instant.now();
        Order order = new Order(
                orderId,
                customerId,
                restaurantId,
                new BigDecimal("250.00"),
                deliveryLat,
                deliveryLng,
                "key-" + orderId,
                "hash-" + orderId,
                now);
        order.markPaid();
        order.applyStatus(OrderStatus.ACCEPTED, now);
        order.applyStatus(OrderStatus.READY, now);
        orderRepository.saveAndFlush(order);
        return orderId;
    }
}
