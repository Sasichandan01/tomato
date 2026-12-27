package com.tomato.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.dto.Coordinates;
import com.tomato.dto.EtaEstimate;
import com.tomato.dto.OrderTrackingEvent;
import com.tomato.dto.OrderTrackingMessage;
import com.tomato.dto.RiderLocationMessage;
import com.tomato.dto.RiderLocationSnapshot;
import com.tomato.entity.Order;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import com.tomato.entity.Restaurant;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.repository.OrderRepository;
import com.tomato.repository.RestaurantRepository;
import com.tomato.security.AuthenticatedUser;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Streams live order status, rider location, and ETA updates over SSE using Redis Pub/Sub.
 * Subscribes to Redis topics before reading the authoritative snapshot so no update is missed,
 * performs Redis listener add/remove outside {@code subscriptionLock}, keeps DB reads outside
 * Redis I/O, sends periodic comment heartbeats, and completes emitters on terminal statuses.
 */
@Service
public class OrderTrackingService implements MessageListener {

    public static final String EVENT_NAME = "tracking";

    private static final Logger log = LoggerFactory.getLogger(OrderTrackingService.class);

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderLocationService riderLocationService;
    private final EtaCalculator etaCalculator;
    private final RedisMessageListenerContainer listenerContainer;
    private final ObjectMapper objectMapper;
    private final long sseTimeoutMillis;
    private final ScheduledExecutorService heartbeatExecutor;

    // Lock order: topicLock -> subscriptionLock. Never hold subscriptionLock during Redis or emitter I/O.
    private final Object topicLock = new Object();
    private final Set<String> subscribedTopics = new HashSet<>();

    private final Object subscriptionLock = new Object();
    private final Map<UUID, OrderChannel> orderChannels = new HashMap<>();
    private final Map<UUID, Set<UUID>> riderToOrders = new HashMap<>();

    public OrderTrackingService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            RiderLocationService riderLocationService,
            EtaCalculator etaCalculator,
            RedisMessageListenerContainer listenerContainer,
            ObjectMapper objectMapper,
            @Value("${app.tracking.sse-timeout-ms:300000}") long sseTimeoutMillis,
            @Value("${app.tracking.heartbeat-interval-ms:15000}") long heartbeatIntervalMillis) {
        if (sseTimeoutMillis <= 0 || heartbeatIntervalMillis <= 0) {
            throw new IllegalStateException("Tracking SSE timeout and heartbeat interval must be positive");
        }
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderLocationService = riderLocationService;
        this.etaCalculator = etaCalculator;
        this.listenerContainer = listenerContainer;
        this.objectMapper = objectMapper;
        this.sseTimeoutMillis = sseTimeoutMillis;
        this.heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sse-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        this.heartbeatExecutor.scheduleAtFixedRate(
                this::sendHeartbeats,
                heartbeatIntervalMillis,
                heartbeatIntervalMillis,
                TimeUnit.MILLISECONDS);
    }

    public SseEmitter subscribe(UUID orderId, AuthenticatedUser actor) {
        // Short independent repository reads (no DB connection held during Redis calls).
        Order initialOrder = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Order not found"));
        ensureCanTrack(initialOrder, actor);

        Restaurant restaurant = restaurantRepository.findById(initialOrder.getRestaurantId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Restaurant not found"));

        Coordinates restaurantLocation = new Coordinates(restaurant.getLat(), restaurant.getLng());
        Coordinates deliveryLocation = new Coordinates(initialOrder.getDeliveryLat(), initialOrder.getDeliveryLng());

        SseEmitter emitter = new SseEmitter(sseTimeoutMillis);
        if (isTerminal(initialOrder.getStatus())) {
            OrderTrackingEvent snapshot = buildEvent(
                    "snapshot",
                    initialOrder.getId(),
                    initialOrder.getStatus(),
                    initialOrder.getPaymentStatus(),
                    initialOrder.getRiderId(),
                    restaurantLocation,
                    deliveryLocation,
                    null,
                    resolveOrderTimestamp(initialOrder));
            sendEvent(emitter, snapshot);
            emitter.complete();
            return emitter;
        }

        // Subscribe to Pub/Sub BEFORE reading the authoritative snapshot so concurrent updates are never missed.
        EmitterSession session = new EmitterSession(emitter);
        registerEmitter(
                initialOrder.getId(),
                initialOrder.getStatus(),
                initialOrder.getPaymentStatus(),
                initialOrder.getRiderId(),
                restaurantLocation,
                deliveryLocation,
                session);

        emitter.onCompletion(() -> unregisterEmitter(orderId, session));
        emitter.onTimeout(() -> {
            unregisterEmitter(orderId, session);
            emitter.complete();
        });
        emitter.onError(ex -> unregisterEmitter(orderId, session));

        syncOrderTopic(orderId);
        if (initialOrder.getRiderId() != null) {
            syncRiderTopic(initialOrder.getRiderId());
        }

        // Re-read fresh DB + Redis snapshot now that the Pub/Sub listener is active.
        Order freshOrder = orderRepository.findById(orderId).orElse(initialOrder);
        UUID previousRiderId = syncSnapshotState(orderId, freshOrder);
        if (!Objects.equals(previousRiderId, freshOrder.getRiderId())) {
            if (previousRiderId != null) {
                syncRiderTopic(previousRiderId);
            }
            if (freshOrder.getRiderId() != null) {
                syncRiderTopic(freshOrder.getRiderId());
            }
        }

        boolean terminal = isTerminal(freshOrder.getStatus());
        Optional<RiderLocationSnapshot> riderSnapshot = (!terminal && freshOrder.getRiderId() != null)
                ? riderLocationService.getRiderLocation(freshOrder.getRiderId())
                : Optional.empty();

        OrderTrackingEvent snapshot = buildEvent(
                "snapshot",
                freshOrder.getId(),
                freshOrder.getStatus(),
                freshOrder.getPaymentStatus(),
                freshOrder.getRiderId(),
                restaurantLocation,
                deliveryLocation,
                riderSnapshot.orElse(null),
                resolveOrderTimestamp(freshOrder));

        if (!sendEvent(emitter, snapshot)) {
            unregisterEmitter(orderId, session);
            return emitter;
        }
        if (terminal) {
            unregisterEmitter(orderId, session);
            emitter.complete();
            return emitter;
        }

        flushBufferedEvents(orderId, session);
        return emitter;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
        byte[] body = message.getBody();
        try {
            if (channel.startsWith(TrackingEventPublisher.ORDER_CHANNEL_PREFIX)) {
                OrderTrackingMessage event = objectMapper.readValue(body, OrderTrackingMessage.class);
                handleOrderUpdate(event);
            } else if (channel.startsWith(TrackingEventPublisher.RIDER_CHANNEL_PREFIX)) {
                RiderLocationMessage event = objectMapper.readValue(body, RiderLocationMessage.class);
                handleRiderLocationUpdate(event);
            }
        } catch (IOException ex) {
            log.warn("Ignoring malformed tracking message on channel {}: {}", channel, ex.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        heartbeatExecutor.shutdownNow();
        List<EmitterSession> remaining = new ArrayList<>();
        synchronized (topicLock) {
            synchronized (subscriptionLock) {
                for (OrderChannel channel : orderChannels.values()) {
                    remaining.addAll(channel.sessions);
                }
                orderChannels.clear();
                riderToOrders.clear();
            }
            for (String topic : subscribedTopics) {
                listenerContainer.removeMessageListener(this, ChannelTopic.of(topic));
            }
            subscribedTopics.clear();
        }
        for (EmitterSession session : remaining) {
            session.emitter.complete();
        }
    }

    private void handleOrderUpdate(OrderTrackingMessage message) {
        if (message == null || message.orderId() == null) {
            return;
        }

        UUID orderId = message.orderId();
        String eventType;
        Coordinates restaurantLocation;
        Coordinates deliveryLocation;
        List<EmitterSession> targets;
        UUID previousRiderId;
        boolean terminal = isTerminal(message.status());

        synchronized (subscriptionLock) {
            OrderChannel channel = orderChannels.get(orderId);
            if (channel == null || channel.sessions.isEmpty()) {
                return;
            }

            previousRiderId = channel.riderId;
            OrderStatus previousStatus = channel.status;
            channel.status = message.status();
            channel.paymentStatus = message.paymentStatus();
            channel.riderId = message.riderId();
            channel.updatedFromPubSub = true;
            restaurantLocation = channel.restaurantLocation;
            deliveryLocation = channel.deliveryLocation;

            eventType = (previousStatus == message.status()
                    && !Objects.equals(previousRiderId, message.riderId()))
                    ? "rider_assigned"
                    : "status";

            targets = new ArrayList<>(channel.sessions);
            if (terminal) {
                detachOrderLocked(orderId, channel);
            } else {
                updateRiderMappingLocked(orderId, previousRiderId, message.riderId());
            }
        }

        if (terminal) {
            syncOrderTopic(orderId);
            if (previousRiderId != null) {
                syncRiderTopic(previousRiderId);
            }
        } else if (!Objects.equals(previousRiderId, message.riderId())) {
            if (previousRiderId != null) {
                syncRiderTopic(previousRiderId);
            }
            if (message.riderId() != null) {
                syncRiderTopic(message.riderId());
            }
        }

        RiderLocationSnapshot riderSnapshot = (!terminal && message.riderId() != null)
                ? riderLocationService.getRiderLocation(message.riderId()).orElse(null)
                : null;

        OrderTrackingEvent event = buildEvent(
                eventType,
                orderId,
                message.status(),
                message.paymentStatus(),
                message.riderId(),
                restaurantLocation,
                deliveryLocation,
                riderSnapshot,
                message.updatedAt() != null ? message.updatedAt() : Instant.now());

        broadcast(orderId, targets, event, terminal);
    }

    private void handleRiderLocationUpdate(RiderLocationMessage message) {
        if (message == null || message.riderId() == null) {
            return;
        }

        UUID riderId = message.riderId();
        List<OrderDispatch> dispatches = new ArrayList<>();
        synchronized (subscriptionLock) {
            Set<UUID> orderIds = riderToOrders.get(riderId);
            if (orderIds == null || orderIds.isEmpty()) {
                return;
            }
            for (UUID orderId : orderIds) {
                OrderChannel channel = orderChannels.get(orderId);
                if (channel == null || channel.sessions.isEmpty() || isTerminal(channel.status)) {
                    continue;
                }
                dispatches.add(new OrderDispatch(
                        orderId,
                        channel.status,
                        channel.paymentStatus,
                        channel.restaurantLocation,
                        channel.deliveryLocation,
                        new ArrayList<>(channel.sessions)));
            }
        }

        RiderLocationSnapshot riderSnapshot = new RiderLocationSnapshot(
                riderId, message.lat(), message.lng(), message.updatedAt(), true);

        for (OrderDispatch dispatch : dispatches) {
            OrderTrackingEvent event = buildEvent(
                    "location",
                    dispatch.orderId,
                    dispatch.status,
                    dispatch.paymentStatus,
                    riderId,
                    dispatch.restaurantLocation,
                    dispatch.deliveryLocation,
                    riderSnapshot,
                    message.updatedAt() != null ? message.updatedAt() : Instant.now());
            broadcast(dispatch.orderId, dispatch.sessions, event, false);
        }
    }

    private void registerEmitter(
            UUID orderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            UUID riderId,
            Coordinates restaurantLocation,
            Coordinates deliveryLocation,
            EmitterSession session) {
        synchronized (subscriptionLock) {
            OrderChannel channel = orderChannels.get(orderId);
            if (channel == null) {
                channel = new OrderChannel(orderId, status, paymentStatus, riderId, restaurantLocation, deliveryLocation);
                orderChannels.put(orderId, channel);
                if (riderId != null) {
                    riderToOrders.computeIfAbsent(riderId, ignored -> new HashSet<>()).add(orderId);
                }
            }
            channel.sessions.add(session);
        }
    }

    private UUID syncSnapshotState(UUID orderId, Order freshOrder) {
        synchronized (subscriptionLock) {
            OrderChannel channel = orderChannels.get(orderId);
            if (channel == null) {
                return freshOrder.getRiderId();
            }
            UUID previousRiderId = channel.riderId;
            // Never let a potentially stale DB snapshot clobber a newer state received via Pub/Sub.
            if (!isTerminal(channel.status) && !channel.updatedFromPubSub) {
                channel.status = freshOrder.getStatus();
                channel.paymentStatus = freshOrder.getPaymentStatus();
                channel.riderId = freshOrder.getRiderId();
                updateRiderMappingLocked(orderId, previousRiderId, freshOrder.getRiderId());
            }
            return previousRiderId;
        }
    }

    private void unregisterEmitter(UUID orderId, EmitterSession session) {
        UUID riderIdToSync = null;
        boolean orderDetached = false;
        synchronized (subscriptionLock) {
            OrderChannel channel = orderChannels.get(orderId);
            if (channel == null) {
                return;
            }
            channel.sessions.remove(session);
            if (channel.sessions.isEmpty()) {
                riderIdToSync = channel.riderId;
                detachOrderLocked(orderId, channel);
                orderDetached = true;
            }
        }
        if (orderDetached) {
            syncOrderTopic(orderId);
            if (riderIdToSync != null) {
                syncRiderTopic(riderIdToSync);
            }
        }
    }

    private void detachOrderLocked(UUID orderId, OrderChannel channel) {
        orderChannels.remove(orderId);
        if (channel.riderId != null) {
            removeRiderMappingLocked(orderId, channel.riderId);
        }
    }

    private void updateRiderMappingLocked(UUID orderId, UUID previousRiderId, UUID nextRiderId) {
        if (Objects.equals(previousRiderId, nextRiderId)) {
            return;
        }
        if (previousRiderId != null) {
            removeRiderMappingLocked(orderId, previousRiderId);
        }
        if (nextRiderId != null) {
            riderToOrders.computeIfAbsent(nextRiderId, ignored -> new HashSet<>()).add(orderId);
        }
    }

    private void removeRiderMappingLocked(UUID orderId, UUID riderId) {
        Set<UUID> orders = riderToOrders.get(riderId);
        if (orders == null) {
            return;
        }
        orders.remove(orderId);
        if (orders.isEmpty()) {
            riderToOrders.remove(riderId);
        }
    }

    private void syncOrderTopic(UUID orderId) {
        String topicName = TrackingEventPublisher.orderChannel(orderId);
        synchronized (topicLock) {
            boolean shouldBeSubscribed;
            synchronized (subscriptionLock) {
                shouldBeSubscribed = orderChannels.containsKey(orderId);
            }
            applyTopicStateLocked(topicName, shouldBeSubscribed);
        }
    }

    private void syncRiderTopic(UUID riderId) {
        String topicName = TrackingEventPublisher.riderChannel(riderId);
        synchronized (topicLock) {
            boolean shouldBeSubscribed;
            synchronized (subscriptionLock) {
                Set<UUID> orders = riderToOrders.get(riderId);
                shouldBeSubscribed = orders != null && !orders.isEmpty();
            }
            applyTopicStateLocked(topicName, shouldBeSubscribed);
        }
    }

    private void applyTopicStateLocked(String topicName, boolean shouldBeSubscribed) {
        boolean currentlySubscribed = subscribedTopics.contains(topicName);
        if (shouldBeSubscribed && !currentlySubscribed) {
            listenerContainer.addMessageListener(this, ChannelTopic.of(topicName));
            subscribedTopics.add(topicName);
        } else if (!shouldBeSubscribed && currentlySubscribed) {
            listenerContainer.removeMessageListener(this, ChannelTopic.of(topicName));
            subscribedTopics.remove(topicName);
        }
    }

    private void broadcast(UUID orderId, List<EmitterSession> targets, OrderTrackingEvent event, boolean completeAfter) {
        for (EmitterSession session : targets) {
            boolean deliverNow;
            synchronized (session.lock) {
                if (!session.snapshotSent) {
                    session.pending.add(new BufferedEvent(event, completeAfter));
                    deliverNow = false;
                } else {
                    deliverNow = true;
                }
            }
            if (!deliverNow) {
                continue;
            }
            boolean sent = sendEvent(session.emitter, event);
            if (!sent) {
                unregisterEmitter(orderId, session);
            } else if (completeAfter) {
                session.emitter.complete();
            }
        }
    }

    private void flushBufferedEvents(UUID orderId, EmitterSession session) {
        while (true) {
            List<BufferedEvent> batch;
            synchronized (session.lock) {
                if (session.pending.isEmpty()) {
                    session.snapshotSent = true;
                    return;
                }
                batch = new ArrayList<>(session.pending);
                session.pending.clear();
            }
            for (BufferedEvent buffered : batch) {
                boolean sent = sendEvent(session.emitter, buffered.event());
                if (!sent) {
                    unregisterEmitter(orderId, session);
                    return;
                }
                if (buffered.completeAfter()) {
                    session.emitter.complete();
                    return;
                }
            }
        }
    }

    private void sendHeartbeats() {
        List<Map.Entry<UUID, EmitterSession>> targets = new ArrayList<>();
        synchronized (subscriptionLock) {
            for (OrderChannel channel : orderChannels.values()) {
                for (EmitterSession session : channel.sessions) {
                    targets.add(Map.entry(channel.orderId, session));
                }
            }
        }
        for (Map.Entry<UUID, EmitterSession> entry : targets) {
            try {
                entry.getValue().emitter.send(SseEmitter.event().comment("ping"));
            } catch (IOException | IllegalStateException ex) {
                unregisterEmitter(entry.getKey(), entry.getValue());
            }
        }
    }

    private boolean sendEvent(SseEmitter emitter, OrderTrackingEvent event) {
        try {
            emitter.send(SseEmitter.event()
                    .name(EVENT_NAME)
                    .data(event, MediaType.APPLICATION_JSON));
            return true;
        } catch (IOException | IllegalStateException ex) {
            return false;
        }
    }

    private OrderTrackingEvent buildEvent(
            String eventType,
            UUID orderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            UUID riderId,
            Coordinates restaurantLocation,
            Coordinates deliveryLocation,
            RiderLocationSnapshot riderSnapshot,
            Instant updatedAt) {
        Coordinates riderLocation = riderSnapshot != null
                ? new Coordinates(riderSnapshot.lat(), riderSnapshot.lng())
                : null;
        EtaEstimate eta = etaCalculator.estimate(status, restaurantLocation, deliveryLocation, riderLocation);
        return new OrderTrackingEvent(
                eventType,
                orderId,
                status,
                paymentStatus,
                riderId,
                riderLocation,
                riderSnapshot != null && riderSnapshot.online(),
                riderSnapshot != null ? riderSnapshot.lastSeenAt() : null,
                eta.distanceKm(),
                eta.etaSeconds(),
                eta.etaMinutes(),
                updatedAt);
    }

    private void ensureCanTrack(Order order, AuthenticatedUser actor) {
        if (actor.role() == Role.ADMIN) {
            return;
        }
        boolean isCustomer = actor.role() == Role.CUSTOMER && order.getCustomerId().equals(actor.id());
        boolean isRestaurant = actor.role() == Role.RESTAURANT && order.getRestaurantId().equals(actor.id());
        boolean isAssignedRider = actor.role() == Role.RIDER
                && order.getRiderId() != null
                && order.getRiderId().equals(actor.id());
        if (!isCustomer && !isRestaurant && !isAssignedRider) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Access denied for this order");
        }
    }

    private static Instant resolveOrderTimestamp(Order order) {
        return switch (order.getStatus()) {
            case DELIVERED -> order.getDeliveredAt() != null ? order.getDeliveredAt() : order.getCreatedAt();
            case CANCELLED -> order.getCancelledAt() != null ? order.getCancelledAt() : order.getCreatedAt();
            case PICKED_UP -> order.getPickedUpAt() != null ? order.getPickedUpAt() : order.getCreatedAt();
            case READY -> order.getReadyAt() != null ? order.getReadyAt() : order.getCreatedAt();
            case ACCEPTED -> order.getAcceptedAt() != null ? order.getAcceptedAt() : order.getCreatedAt();
            case PLACED -> order.getCreatedAt();
        };
    }

    private static boolean isTerminal(OrderStatus status) {
        return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
    }

    private record BufferedEvent(OrderTrackingEvent event, boolean completeAfter) {
    }

    private static final class EmitterSession {
        private final SseEmitter emitter;
        private final Object lock = new Object();
        private boolean snapshotSent;
        private final List<BufferedEvent> pending = new ArrayList<>();

        private EmitterSession(SseEmitter emitter) {
            this.emitter = emitter;
        }
    }

    private static final class OrderChannel {
        private final UUID orderId;
        private OrderStatus status;
        private PaymentStatus paymentStatus;
        private UUID riderId;
        private boolean updatedFromPubSub;
        private final Coordinates restaurantLocation;
        private final Coordinates deliveryLocation;
        private final List<EmitterSession> sessions = new ArrayList<>();

        private OrderChannel(
                UUID orderId,
                OrderStatus status,
                PaymentStatus paymentStatus,
                UUID riderId,
                Coordinates restaurantLocation,
                Coordinates deliveryLocation) {
            this.orderId = orderId;
            this.status = status;
            this.paymentStatus = paymentStatus;
            this.riderId = riderId;
            this.restaurantLocation = restaurantLocation;
            this.deliveryLocation = deliveryLocation;
        }
    }

    private record OrderDispatch(
            UUID orderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            Coordinates restaurantLocation,
            Coordinates deliveryLocation,
            List<EmitterSession> sessions
    ) {
    }
}
