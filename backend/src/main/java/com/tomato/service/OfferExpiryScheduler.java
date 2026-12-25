package com.tomato.service;

import java.util.List;
import java.util.UUID;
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
    private final int batchSize;

    public OfferExpiryScheduler(
            OfferExpiryService offerExpiryService,
            DispatchQueuePublisher dispatchQueuePublisher,
            @Value("${app.dispatch.batch-size:20}") int batchSize) {
        this.offerExpiryService = offerExpiryService;
        this.dispatchQueuePublisher = dispatchQueuePublisher;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.expiry-check-interval-ms:1000}")
    public void sweepExpiredOffers() {
        try {
            offerExpiryService.cancelStaleOffersForNonReadyOrders();
            List<UUID> expiredOrderIds = offerExpiryService.expireOverdueOffers();
            for (UUID orderId : expiredOrderIds) {
                dispatchQueuePublisher.enqueue(orderId);
            }
        } catch (RuntimeException ex) {
            log.warn("Offer expiry sweep failed: {}", ex.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${app.dispatch.requeue-interval-ms:5000}")
    public void requeueUnassignedReadyOrders() {
        try {
            List<UUID> orderIds = offerExpiryService.findUnassignedReadyOrderIds(batchSize);
            for (UUID orderId : orderIds) {
                dispatchQueuePublisher.enqueue(orderId);
            }
        } catch (RuntimeException ex) {
            log.warn("Unassigned READY order re-queue failed: {}", ex.getMessage());
        }
    }
}
