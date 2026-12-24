package com.tomato.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.dto.OrderTrackingMessage;
import com.tomato.dto.RiderLocationMessage;
import com.tomato.event.OrderTrackingChangedEvent;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class TrackingEventPublisher {

    public static final String ORDER_CHANNEL_PREFIX = "tracking:order:";
    public static final String RIDER_CHANNEL_PREFIX = "tracking:rider:";

    private static final Logger log = LoggerFactory.getLogger(TrackingEventPublisher.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public TrackingEventPublisher(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public static String orderChannel(UUID orderId) {
        return ORDER_CHANNEL_PREFIX + orderId;
    }

    public static String riderChannel(UUID riderId) {
        return RIDER_CHANNEL_PREFIX + riderId;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderTrackingChanged(OrderTrackingChangedEvent event) {
        OrderTrackingMessage message = new OrderTrackingMessage(
                event.orderId(),
                event.status(),
                event.paymentStatus(),
                event.riderId(),
                event.updatedAt());
        publish(orderChannel(event.orderId()), message);
    }

    public void publishRiderLocation(UUID riderId, double lat, double lng, Instant updatedAt) {
        RiderLocationMessage message = new RiderLocationMessage(riderId, lat, lng, updatedAt);
        publish(riderChannel(riderId), message);
    }

    private void publish(String channel, Object payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            redisTemplate.convertAndSend(channel, json);
        } catch (JsonProcessingException | RuntimeException ex) {
            // Postgres and Redis GEO remain the source of truth; SSE failures must never break writes.
            log.warn("Failed to publish tracking event to channel {}: {}", channel, ex.getMessage());
        }
    }
}
