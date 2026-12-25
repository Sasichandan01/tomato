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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Streams live order status, rider location, and ETA updates over SSE using Redis Pub/Sub.
 * Ref-counts order and rider topic subscriptions so idle topics are detached immediately,
 * sends periodic comment heartbeats to keep proxies (e.g. Caddy) from closing connections,
 * and completes emitters automatically on terminal statuses ({@code DELIVERED}/{@code CANCELLED}).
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

    // Guards active order/rider subscriptions and topic ref-counts. Never held during emitter I/O.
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

    @Transactional(readOnly = true)
    public SseEmitter subscribe(UUID orderId, AuthenticatedUser actor) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Order not found"));
        ensureCanTrack(order, actor);

        Restaurant restaurant = restaurantRepository.findById(order.getRestaurantId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Restaurant not found"));

        Coordinates restaurantLocation = new Coordinates(restaurant.getLat(), restaurant.getLng());
        Coordinates deliveryLocation = new Coordinates(order.getDeliveryLat(), order.getDeliveryLng());
        Optional<RiderLocationSnapshot> riderSnapshot = order.getRiderId() != null
                ? riderLocationService.getRiderLocation(order.getRiderId())
                : Optional.empty();

        OrderTrackingEvent snapshot = buildEvent(
                "snapshot",
                order.getId(),
                order.getStatus(),
                order.getPaymentStatus(),
                order.getRiderId(),
                restaurantLocation,
                deliveryLocation,
                riderSnapshot.orElse(null),
                resolveOrderTimestamp(order));

        SseEmitter emitter = new SseEmitter(sseTimeoutMillis);
        if (isTerminal(order.getStatus())) {
            sendEvent(emitter, snapshot);
            emitter.complete();
            return emitter;
        }

        registerEmitter(
                order.getId(),
                order.getStatus(),
                order.getPaymentStatus(),
                order.getRiderId(),
                restaurantLocation,
                deliveryLocation,
                emitter);

        emitter.onCompletion(() -> unregisterEmitter(order.getId(), emitter));
        emitter.onTimeout(() -> {
            unregisterEmitter(order.getId(), emitter);
            emitter.complete();
        });
        emitter.onError(ex -> unregisterEmitter(order.getId(), emitter));

        if (!sendEvent(emitter, snapshot)) {
            unregisterEmitter(order.getId(), emitter);
        }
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
        List<SseEmitter> remaining = new ArrayList<>();
        synchronized (subscriptionLock) {
            for (OrderChannel channel : orderChannels.values()) {
                remaining.addAll(channel.emitters);
                listenerContainer.removeMessageListener(
                        this, ChannelTopic.of(TrackingEventPublisher.orderChannel(channel.orderId)));
            }
            for (UUID riderId : riderToOrders.keySet()) {
                listenerContainer.removeMessageListener(
                        this, ChannelTopic.of(TrackingEventPublisher.riderChannel(riderId)));
            }
            orderChannels.clear();
            riderToOrders.clear();
        }
        for (SseEmitter emitter : remaining) {
            emitter.complete();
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
        List<SseEmitter> targets;
        boolean terminal = isTerminal(message.status());

        synchronized (subscriptionLock) {
            OrderChannel channel = orderChannels.get(orderId);
            if (channel == null || channel.emitters.isEmpty()) {
                return;
            }

            UUID previousRiderId = channel.riderId;
            OrderStatus previousStatus = channel.status;
            channel.status = message.status();
            channel.paymentStatus = message.paymentStatus();
            channel.riderId = message.riderId();
            restaurantLocation = channel.restaurantLocation;
            deliveryLocation = channel.deliveryLocation;

            eventType = (previousStatus == message.status()
                    && !Objects.equals(previousRiderId, message.riderId()))
                    ? "rider_assigned"
                    : "status";

            if (terminal) {
                targets = new ArrayList<>(channel.emitters);
                detachOrderLocked(orderId, channel);
            } else {
                syncRiderSubscriptionLocked(orderId, previousRiderId, message.riderId());
                targets = new ArrayList<>(channel.emitters);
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
                if (channel == null || channel.emitters.isEmpty() || isTerminal(channel.status)) {
                    continue;
                }
                dispatches.add(new OrderDispatch(
                        orderId,
                        channel.status,
                        channel.paymentStatus,
                        channel.restaurantLocation,
                        channel.deliveryLocation,
                        new ArrayList<>(channel.emitters)));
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
            broadcast(dispatch.orderId, dispatch.emitters, event, false);
        }
    }

    private void registerEmitter(
            UUID orderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            UUID riderId,
            Coordinates restaurantLocation,
            Coordinates deliveryLocation,
            SseEmitter emitter) {
        synchronized (subscriptionLock) {
            OrderChannel channel = orderChannels.get(orderId);
            if (channel == null) {
                channel = new OrderChannel(orderId, status, paymentStatus, riderId, restaurantLocation, deliveryLocation);
                orderChannels.put(orderId, channel);
                listenerContainer.addMessageListener(
                        this, ChannelTopic.of(TrackingEventPublisher.orderChannel(orderId)));
                if (riderId != null) {
                    subscribeRiderLocked(orderId, riderId);
                }
            }
            channel.emitters.add(emitter);
        }
    }

    private void unregisterEmitter(UUID orderId, SseEmitter emitter) {
        synchronized (subscriptionLock) {
            OrderChannel channel = orderChannels.get(orderId);
            if (channel == null) {
                return;
            }
            channel.emitters.remove(emitter);
            if (channel.emitters.isEmpty()) {
                detachOrderLocked(orderId, channel);
            }
        }
    }

    private void detachOrderLocked(UUID orderId, OrderChannel channel) {
        orderChannels.remove(orderId);
        listenerContainer.removeMessageListener(
                this, ChannelTopic.of(TrackingEventPublisher.orderChannel(orderId)));
        if (channel.riderId != null) {
            unsubscribeRiderLocked(orderId, channel.riderId);
        }
    }

    private void syncRiderSubscriptionLocked(UUID orderId, UUID previousRiderId, UUID nextRiderId) {
        if (Objects.equals(previousRiderId, nextRiderId)) {
            return;
        }
        if (previousRiderId != null) {
            unsubscribeRiderLocked(orderId, previousRiderId);
        }
        if (nextRiderId != null) {
            subscribeRiderLocked(orderId, nextRiderId);
        }
    }

    private void subscribeRiderLocked(UUID orderId, UUID riderId) {
        Set<UUID> orders = riderToOrders.computeIfAbsent(riderId, id -> {
            listenerContainer.addMessageListener(
                    this, ChannelTopic.of(TrackingEventPublisher.riderChannel(id)));
            return new HashSet<>();
        });
        orders.add(orderId);
    }

    private void unsubscribeRiderLocked(UUID orderId, UUID riderId) {
        Set<UUID> orders = riderToOrders.get(riderId);
        if (orders == null) {
            return;
        }
        orders.remove(orderId);
        if (orders.isEmpty()) {
            riderToOrders.remove(riderId);
            listenerContainer.removeMessageListener(
                    this, ChannelTopic.of(TrackingEventPublisher.riderChannel(riderId)));
        }
    }

    private void broadcast(UUID orderId, List<SseEmitter> targets, OrderTrackingEvent event, boolean completeAfter) {
        for (SseEmitter emitter : targets) {
            boolean sent = sendEvent(emitter, event);
            if (!sent) {
                unregisterEmitter(orderId, emitter);
            } else if (completeAfter) {
                emitter.complete();
            }
        }
    }

    private void sendHeartbeats() {
        List<Map.Entry<UUID, SseEmitter>> targets = new ArrayList<>();
        synchronized (subscriptionLock) {
            for (OrderChannel channel : orderChannels.values()) {
                for (SseEmitter emitter : channel.emitters) {
                    targets.add(Map.entry(channel.orderId, emitter));
                }
            }
        }
        for (Map.Entry<UUID, SseEmitter> entry : targets) {
            try {
                entry.getValue().send(SseEmitter.event().comment("ping"));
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

    private static final class OrderChannel {
        private final UUID orderId;
        private OrderStatus status;
        private PaymentStatus paymentStatus;
        private UUID riderId;
        private final Coordinates restaurantLocation;
        private final Coordinates deliveryLocation;
        private final List<SseEmitter> emitters = new ArrayList<>();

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
            List<SseEmitter> emitters
    ) {
    }
}
