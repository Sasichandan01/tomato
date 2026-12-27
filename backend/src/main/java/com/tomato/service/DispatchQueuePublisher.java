package com.tomato.service;

import com.tomato.event.OrderReadyEvent;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class DispatchQueuePublisher {

    public static final String ORDER_ID_FIELD = "order_id";

    private static final Logger log = LoggerFactory.getLogger(DispatchQueuePublisher.class);
    private static final byte[] ORDER_ID_FIELD_BYTES = ORDER_ID_FIELD.getBytes(StandardCharsets.UTF_8);

    private final StringRedisTemplate redisTemplate;
    private final String streamKey;
    private final byte[] streamKeyBytes;

    public DispatchQueuePublisher(
            StringRedisTemplate redisTemplate,
            @Value("${app.dispatch.stream-key:dispatch:orders}") String streamKey) {
        this.redisTemplate = redisTemplate;
        this.streamKey = streamKey;
        this.streamKeyBytes = streamKey.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Publishes only after commit so the dispatch worker never reads an uncommitted or rolled-back order.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderReady(OrderReadyEvent event) {
        enqueue(event.orderId());
    }

    public void enqueue(UUID orderId) {
        if (orderId == null) {
            return;
        }
        try {
            MapRecord<String, String, String> record = StreamRecords
                    .mapBacked(Map.of(ORDER_ID_FIELD, orderId.toString()))
                    .withStreamKey(streamKey);
            redisTemplate.opsForStream().add(record);
        } catch (RuntimeException ex) {
            // Postgres stays the source of truth; the scheduler re-queues READY orders if Redis is unreachable.
            log.warn("Failed to enqueue order {} to stream {}: {}", orderId, streamKey, ex.getMessage());
        }
    }

    public void enqueueAll(Collection<UUID> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) {
            return;
        }
        try {
            redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
                for (UUID orderId : orderIds) {
                    if (orderId != null) {
                        byte[] orderIdBytes = orderId.toString().getBytes(StandardCharsets.UTF_8);
                        connection.streamCommands().xAdd(
                                MapRecord.create(streamKeyBytes, Map.of(ORDER_ID_FIELD_BYTES, orderIdBytes)));
                    }
                }
                return null;
            });
        } catch (RuntimeException ex) {
            log.warn("Failed to batch-enqueue {} order(s) to stream {}: {}", orderIds.size(), streamKey, ex.getMessage());
        }
    }
}
