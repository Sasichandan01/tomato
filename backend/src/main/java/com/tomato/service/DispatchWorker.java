package com.tomato.service;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Polls the Redis Streams dispatch queue via a consumer group so HTTP requests never run dispatch inline.
 * Messages are always acknowledged after processing; retries for unassigned orders or expired offers
 * are driven by {@link OfferExpiryScheduler} from PostgreSQL state rather than infinite stream redelivery.
 */
@Component
@ConditionalOnProperty(name = "app.dispatch.enabled", havingValue = "true", matchIfMissing = true)
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final StringRedisTemplate redisTemplate;
    private final DispatchService dispatchService;
    private final String streamKey;
    private final String consumerGroup;
    private final String consumerName;
    private final int batchSize;
    private volatile boolean groupInitialized;

    public DispatchWorker(
            StringRedisTemplate redisTemplate,
            DispatchService dispatchService,
            @Value("${app.dispatch.stream-key:dispatch:orders}") String streamKey,
            @Value("${app.dispatch.consumer-group:dispatch-workers}") String consumerGroup,
            @Value("${app.dispatch.batch-size:20}") int batchSize) {
        this.redisTemplate = redisTemplate;
        this.dispatchService = dispatchService;
        this.streamKey = streamKey;
        this.consumerGroup = consumerGroup;
        this.consumerName = "worker-" + UUID.randomUUID();
        this.batchSize = batchSize;
    }

    @SuppressWarnings("unchecked")
    @Scheduled(fixedDelayString = "${app.dispatch.poll-interval-ms:500}")
    public void pollStream() {
        try {
            ensureConsumerGroup();
            List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().read(
                    Consumer.from(consumerGroup, consumerName),
                    StreamReadOptions.empty().count(batchSize),
                    StreamOffset.create(streamKey, ReadOffset.lastConsumed()));
            if (records == null || records.isEmpty()) {
                return;
            }
            for (MapRecord<String, Object, Object> record : records) {
                processRecord(record);
            }
        } catch (RuntimeException ex) {
            // Re-ensure group on next tick in case Redis restarted or the stream was dropped.
            groupInitialized = false;
            log.warn("Dispatch worker poll failed: {}", ex.getMessage());
        }
    }

    private void processRecord(MapRecord<String, Object, Object> record) {
        try {
            Object rawOrderId = record.getValue().get(DispatchQueuePublisher.ORDER_ID_FIELD);
            if (rawOrderId == null) {
                log.warn("Ignoring dispatch stream message {} missing {}", record.getId(), DispatchQueuePublisher.ORDER_ID_FIELD);
            } else {
                UUID orderId = UUID.fromString(rawOrderId.toString());
                dispatchService.dispatchOrder(orderId);
            }
        } catch (IllegalArgumentException ex) {
            log.warn("Ignoring dispatch stream message {} with invalid order_id: {}", record.getId(), ex.getMessage());
        } finally {
            try {
                redisTemplate.opsForStream().acknowledge(streamKey, consumerGroup, record.getId());
            } catch (RuntimeException ex) {
                log.warn("Failed to acknowledge dispatch message {}: {}", record.getId(), ex.getMessage());
            }
        }
    }

    private void ensureConsumerGroup() {
        if (groupInitialized) {
            return;
        }
        try {
            redisTemplate.opsForStream().createGroup(streamKey, ReadOffset.from("0"), consumerGroup);
        } catch (RuntimeException ex) {
            if (!isBusyGroup(ex)) {
                throw ex;
            }
        }
        groupInitialized = true;
    }

    private boolean isBusyGroup(Throwable ex) {
        Throwable current = ex;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.contains("BUSYGROUP")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
