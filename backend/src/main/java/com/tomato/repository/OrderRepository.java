package com.tomato.repository;

import com.tomato.entity.Order;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderRepository extends JpaRepository<Order, UUID> {

    @Query("SELECT o FROM Order o LEFT JOIN FETCH o.items WHERE o.customerId = :customerId AND o.idempotencyKey = :idempotencyKey")
    Optional<Order> findByCustomerIdAndIdempotencyKeyWithItems(
            @Param("customerId") UUID customerId,
            @Param("idempotencyKey") String idempotencyKey);

    @Query("SELECT o FROM Order o LEFT JOIN FETCH o.items WHERE o.id = :id")
    Optional<Order> findByIdWithItems(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") UUID id);

    @Query("""
            SELECT COUNT(o) FROM Order o
            WHERE o.riderId = :riderId
              AND o.status IN (
                  com.tomato.entity.OrderStatus.READY,
                  com.tomato.entity.OrderStatus.PICKED_UP)
            """)
    long countActiveOrdersByRiderId(@Param("riderId") UUID riderId);

    @Query("""
            SELECT o.riderId AS riderId, COUNT(o) AS count FROM Order o
            WHERE o.riderId IN :riderIds
              AND o.status IN (
                  com.tomato.entity.OrderStatus.READY,
                  com.tomato.entity.OrderStatus.PICKED_UP)
            GROUP BY o.riderId
            """)
    List<RiderCountProjection> countActiveOrdersByRiderIds(@Param("riderIds") Collection<UUID> riderIds);

    @Query("""
            SELECT o FROM Order o
            WHERE o.riderId = :riderId
              AND o.status IN (
                  com.tomato.entity.OrderStatus.READY,
                  com.tomato.entity.OrderStatus.PICKED_UP)
            ORDER BY o.readyAt ASC NULLS LAST, o.createdAt ASC
            """)
    List<Order> findActiveOrdersByRiderId(@Param("riderId") UUID riderId);

    @Query("""
            SELECT o FROM Order o
            WHERE o.riderId IN :riderIds
              AND o.status IN (
                  com.tomato.entity.OrderStatus.READY,
                  com.tomato.entity.OrderStatus.PICKED_UP)
            ORDER BY o.readyAt ASC NULLS LAST, o.createdAt ASC
            """)
    List<Order> findActiveOrdersByRiderIds(@Param("riderIds") Collection<UUID> riderIds);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Order o
            SET o.batchId = :batchId
            WHERE o.id IN :orderIds
              AND o.riderId = :riderId
            """)
    int assignBatchToOrders(
            @Param("orderIds") List<UUID> orderIds,
            @Param("riderId") UUID riderId,
            @Param("batchId") UUID batchId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Order o
            SET o.riderId = :riderId
            WHERE o.id = :orderId
              AND o.status = com.tomato.entity.OrderStatus.READY
              AND o.riderId IS NULL
            """)
    int assignRiderIfReady(@Param("orderId") UUID orderId, @Param("riderId") UUID riderId);

    @Query(value = """
            SELECT COUNT(*) FROM orders o
            JOIN restaurants r ON r.id = o.restaurant_id
            WHERE o.status = 'READY'
              AND o.rider_id IS NULL
              AND (6371.0 * acos(LEAST(1.0, GREATEST(-1.0,
                    cos(radians(:lat)) * cos(radians(r.lat)) * cos(radians(r.lng) - radians(:lng))
                    + sin(radians(:lat)) * sin(radians(r.lat)))))) <= :radiusKm
            """, nativeQuery = true)
    long countUnassignedReadyOrdersNear(
            @Param("lat") double lat,
            @Param("lng") double lng,
            @Param("radiusKm") double radiusKm);

    @Query(value = """
            SELECT o.id FROM orders o
            WHERE o.status = 'READY'
              AND o.rider_id IS NULL
              AND NOT EXISTS (
                  SELECT 1 FROM delivery_offers d
                  WHERE d.order_id = o.id
                    AND d.status = 'PENDING'
              )
            ORDER BY o.ready_at ASC NULLS LAST, o.created_at ASC, o.id ASC
            LIMIT :limit OFFSET :offset
            """, nativeQuery = true)
    List<UUID> findUnassignedReadyOrderIds(@Param("limit") int limit, @Param("offset") int offset);

    default List<UUID> findUnassignedReadyOrderIds(int limit) {
        return findUnassignedReadyOrderIds(limit, 0);
    }
}
