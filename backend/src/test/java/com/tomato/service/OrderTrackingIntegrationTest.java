package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.dto.OrderTrackingEvent;
import com.tomato.entity.DeliveryOffer;
import com.tomato.entity.DeliveryOfferStatus;
import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.Restaurant;
import com.tomato.entity.Rider;
import com.tomato.entity.Role;
import com.tomato.entity.User;
import com.tomato.repository.DeliveryOfferRepository;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import com.tomato.repository.RiderRepository;
import com.tomato.repository.UserRepository;
import com.tomato.security.AuthenticatedUser;
import com.tomato.security.JwtService;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "app.dispatch.enabled=false",
            "app.jwt.secret=this-is-a-test-secret-key-at-least-32-bytes",
            "app.payment.webhook-secret=test-webhook-secret",
            "app.tracking.average-speed-kmh=25",
            "app.tracking.sse-timeout-ms=30000",
            "app.tracking.heartbeat-interval-ms=10000"
        })
@Testcontainers(disabledWithoutDocker = true)
class OrderTrackingIntegrationTest {

    private static final double RESTAURANT_LAT = 12.9716;
    private static final double RESTAURANT_LNG = 77.5946;
    private static final double DELIVERY_LAT = 12.9941;
    private static final double DELIVERY_LNG = 77.5946;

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

    @LocalServerPort
    private int port;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RestaurantRepository restaurantRepository;

    @Autowired
    private RiderRepository riderRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private DeliveryOfferRepository deliveryOfferRepository;

    @Autowired
    private OrderService orderService;

    @Autowired
    private OfferService offerService;

    @Autowired
    private RiderLocationService riderLocationService;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @BeforeEach
    void cleanState() {
        jdbcTemplate.execute("TRUNCATE TABLE delivery_offers, order_items, payment_events, orders, riders, restaurants, users CASCADE");
        redisTemplate.delete(List.of(RiderLocationService.GEO_KEY, RiderLocationService.LAST_SEEN_KEY));
    }

    @Test
    void streamsSnapshotStatusRiderAssignmentLocationAndTerminalEvent() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createRestaurant(RESTAURANT_LAT, RESTAURANT_LNG);
        UUID riderId = createRider(2);
        UUID orderId = createAcceptedPaidOrder(customerId, restaurantId);

        String customerToken = jwtService.generateToken(customerId, Role.CUSTOMER);
        BlockingQueue<OrderTrackingEvent> events = new LinkedBlockingQueue<>();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/orders/" + orderId + "/track"))
                .header("Authorization", "Bearer " + customerToken)
                .header("Accept", "text/event-stream")
                .GET()
                .build();

        CompletableFuture<Void> streamDone = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                .thenAccept(response -> {
                    assertThat(response.statusCode()).isEqualTo(200);
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (line.startsWith("data:")) {
                                String json = line.substring(5).trim();
                                if (!json.isEmpty()) {
                                    events.add(objectMapper.readValue(json, OrderTrackingEvent.class));
                                }
                            }
                        }
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                });

        OrderTrackingEvent snapshot = events.poll(5, TimeUnit.SECONDS);
        assertThat(snapshot).isNotNull();
        assertThat(snapshot.eventType()).isEqualTo("snapshot");
        assertThat(snapshot.orderId()).isEqualTo(orderId);
        assertThat(snapshot.status()).isEqualTo(OrderStatus.ACCEPTED);
        assertThat(snapshot.riderId()).isNull();
        assertThat(snapshot.etaSeconds()).isGreaterThan(0);

        // Give the Redis listener container a moment to register the topic subscription.
        Thread.sleep(150);

        orderService.updateOrderStatus(orderId, OrderStatus.READY, new AuthenticatedUser(restaurantId, Role.RESTAURANT));
        OrderTrackingEvent readyEvent = events.poll(5, TimeUnit.SECONDS);
        assertThat(readyEvent).isNotNull();
        assertThat(readyEvent.eventType()).isEqualTo("status");
        assertThat(readyEvent.status()).isEqualTo(OrderStatus.READY);

        Instant now = Instant.now();
        DeliveryOffer offer = deliveryOfferRepository.saveAndFlush(new DeliveryOffer(
                UUID.randomUUID(), orderId, riderId, DeliveryOfferStatus.PENDING, now.plusSeconds(30), now));
        offerService.acceptOffer(riderId, offer.getId(), new AuthenticatedUser(riderId, Role.RIDER));

        OrderTrackingEvent assignedEvent = events.poll(5, TimeUnit.SECONDS);
        assertThat(assignedEvent).isNotNull();
        assertThat(assignedEvent.eventType()).isEqualTo("rider_assigned");
        assertThat(assignedEvent.riderId()).isEqualTo(riderId);

        Thread.sleep(150);

        riderLocationService.updateLocation(
                riderId, 12.9828, 77.5946, new AuthenticatedUser(riderId, Role.RIDER));
        OrderTrackingEvent locationBeforePickup = events.poll(5, TimeUnit.SECONDS);
        assertThat(locationBeforePickup).isNotNull();
        assertThat(locationBeforePickup.eventType()).isEqualTo("location");
        assertThat(locationBeforePickup.riderId()).isEqualTo(riderId);
        assertThat(locationBeforePickup.riderOnline()).isTrue();
        assertThat(locationBeforePickup.riderLocation().lat()).isEqualTo(12.9828);

        orderService.updateOrderStatus(orderId, OrderStatus.PICKED_UP, new AuthenticatedUser(riderId, Role.RIDER));
        OrderTrackingEvent pickedUpEvent = events.poll(5, TimeUnit.SECONDS);
        assertThat(pickedUpEvent).isNotNull();
        assertThat(pickedUpEvent.status()).isEqualTo(OrderStatus.PICKED_UP);

        riderLocationService.updateLocation(
                riderId, 12.9900, 77.5946, new AuthenticatedUser(riderId, Role.RIDER));
        OrderTrackingEvent closerLocation = events.poll(5, TimeUnit.SECONDS);
        assertThat(closerLocation).isNotNull();
        assertThat(closerLocation.eventType()).isEqualTo("location");
        assertThat(closerLocation.etaSeconds()).isLessThan(pickedUpEvent.etaSeconds());

        orderService.updateOrderStatus(orderId, OrderStatus.DELIVERED, new AuthenticatedUser(riderId, Role.RIDER));
        OrderTrackingEvent deliveredEvent = events.poll(5, TimeUnit.SECONDS);
        assertThat(deliveredEvent).isNotNull();
        assertThat(deliveredEvent.status()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(deliveredEvent.etaSeconds()).isEqualTo(0);

        // Stream completes automatically after terminal status.
        streamDone.get(5, TimeUnit.SECONDS);
    }

    @Test
    void rejectsAnotherCustomerWith403Json() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID otherCustomerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createRestaurant(RESTAURANT_LAT, RESTAURANT_LNG);
        UUID orderId = createAcceptedPaidOrder(customerId, restaurantId);

        String otherToken = jwtService.generateToken(otherCustomerId, Role.CUSTOMER);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/orders/" + orderId + "/track"))
                .header("Authorization", "Bearer " + otherToken)
                .header("Accept", "text/event-stream")
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("application/json");
    }

    private UUID createUser(Role role) {
        UUID id = UUID.randomUUID();
        userRepository.saveAndFlush(new User(id, role, role.name().toLowerCase() + "-" + id + "@test.local", role.name(), "hash", Instant.now()));
        return id;
    }

    private UUID createRestaurant(double lat, double lng) {
        UUID id = createUser(Role.RESTAURANT);
        restaurantRepository.saveAndFlush(new Restaurant(id, "Test Kitchen", lat, lng));
        return id;
    }

    private UUID createRider(int capacity) {
        UUID id = createUser(Role.RIDER);
        riderRepository.saveAndFlush(new Rider(id, capacity, Instant.now()));
        return id;
    }

    private UUID createAcceptedPaidOrder(UUID customerId, UUID restaurantId) {
        UUID orderId = UUID.randomUUID();
        Instant now = Instant.now();
        Order order = new Order(
                orderId,
                customerId,
                restaurantId,
                new BigDecimal("250.00"),
                DELIVERY_LAT,
                DELIVERY_LNG,
                "key-" + orderId,
                "hash-" + orderId,
                now);
        order.markPaid();
        order.applyStatus(OrderStatus.ACCEPTED, now);
        orderRepository.saveAndFlush(order);
        return orderId;
    }
}
