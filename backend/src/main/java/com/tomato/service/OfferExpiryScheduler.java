package com.tomato.service;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic recovery loop backed by PostgreSQL:
 * expires overdue PENDING offers so dispatch moves to the next rider, and re-queues
 * READY orders that have no rider or pending offer (covering Redis restarts or failed enqueues).
 */
@Component
@ConditionalOnProperty(name = "app.dispatch.enabled", havingValue = "true", matchIfMissing = true)
public class OfferExpiryScheduler {

    private static final Logger log = LoggerFactory.getLogger(OfferExpiryScheduler.class);

    private final OfferExpiryService offerExpiryService;
    private final DispatchQueuePublisher dispatchQueuePublisher;
    private final int requeueBatchSize;
    private final AtomicInteger requeueOffset = new AtomicInteger(0);

    public OfferExpiryScheduler(
            OfferExpiryService offerExpiryService,
            DispatchQueuePublisher dispatchQueuePublisher,
            @Value("${app.dispatch.requeue-batch-size:100}") int requeueBatchSize) {
        this.offerExpiryService = offerExpiryService;
        this.dispatchQueuePublisher = dispatchQueuePublisher;
        this.requeueBatchSize = Math.max(1, requeueBatchSize);
    }

    @Scheduled(fixedDelayString = "${app.dispatch.expiry-check-interval-ms:1000}")
    public void sweepExpiredOffers() {
        try {
            offerExpiryService.cancelStaleOffersForNonReadyOrders();
            List<UUID> expiredOrderIds = offerExpiryService.expireOverdueOffers();
            dispatchQueuePublisher.enqueueAll(expiredOrderIds);
        } catch (RuntimeException ex) {
            log.warn("Offer expiry sweep failed: {}", ex.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${app.dispatch.requeue-interval-ms:5000}")
    public void requeueUnassignedReadyOrders() {
        try {
            int offset = requeueOffset.get();
            List<UUID> orderIds = offerExpiryService.findUnassignedReadyOrderIds(requeueBatchSize, offset);
            if (orderIds.isEmpty() && offset > 0) {
                requeueOffset.set(0);
                orderIds = offerExpiryService.findUnassignedReadyOrderIds(requeueBatchSize, 0);
            }
            if (orderIds.size() < requeueBatchSize) {
                requeueOffset.set(0);
            } else {
                requeueOffset.set(offset + orderIds.size());
            }
            dispatchQueuePublisher.enqueueAll(orderIds);
        } catch (RuntimeException ex) {
            log.warn("Unassigned READY order re-queue failed: {}", ex.getMessage());
        }
    }
}
