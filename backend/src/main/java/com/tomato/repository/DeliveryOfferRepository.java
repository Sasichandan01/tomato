package com.tomato.repository;

import com.tomato.entity.DeliveryOffer;
import com.tomato.entity.DeliveryOfferStatus;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface DeliveryOfferRepository extends JpaRepository<DeliveryOffer, UUID> {

    @Query("""
            SELECT o FROM DeliveryOffer o
            WHERE o.riderId = :riderId
              AND o.status = com.tomato.entity.DeliveryOfferStatus.PENDING
              AND o.expiresAt > :now
            ORDER BY o.createdAt ASC
            """)
    List<DeliveryOffer> findActivePendingOffersByRider(
            @Param("riderId") UUID riderId,
            @Param("now") Instant now);

    boolean existsByOrderIdAndStatus(UUID orderId, DeliveryOfferStatus status);

    long countByOrderIdAndStatus(UUID orderId, DeliveryOfferStatus status);

    @Query("""
            SELECT DISTINCT o.riderId FROM DeliveryOffer o
            WHERE o.orderId = :orderId
              AND o.status IN (
                  com.tomato.entity.DeliveryOfferStatus.EXPIRED,
                  com.tomato.entity.DeliveryOfferStatus.REJECTED)
            """)
    List<UUID> findPreviouslyFailedRiderIds(@Param("orderId") UUID orderId);

    @Query("""
            SELECT COUNT(o) FROM DeliveryOffer o
            WHERE o.riderId = :riderId
              AND o.status = com.tomato.entity.DeliveryOfferStatus.PENDING
              AND o.expiresAt > :now
            """)
    long countActivePendingOffersByRider(
            @Param("riderId") UUID riderId,
            @Param("now") Instant now);

    @Query("""
            SELECT o.riderId AS riderId, COUNT(o) AS count FROM DeliveryOffer o
            WHERE o.riderId IN :riderIds
              AND o.status = com.tomato.entity.DeliveryOfferStatus.PENDING
              AND o.expiresAt > :now
            GROUP BY o.riderId
            """)
    List<RiderCountProjection> countActivePendingOffersByRiderIds(
            @Param("riderIds") Collection<UUID> riderIds,
            @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE DeliveryOffer o
            SET o.status = com.tomato.entity.DeliveryOfferStatus.ACCEPTED,
                o.respondedAt = :now
            WHERE o.id = :offerId
              AND o.riderId = :riderId
              AND o.status = com.tomato.entity.DeliveryOfferStatus.PENDING
              AND o.expiresAt > :now
            """)
    int acceptOfferIfPending(
            @Param("offerId") UUID offerId,
            @Param("riderId") UUID riderId,
            @Param("now") Instant now);
}
