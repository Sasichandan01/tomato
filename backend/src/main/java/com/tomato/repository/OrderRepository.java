package com.tomato.repository;

import com.tomato.entity.Order;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderRepository extends JpaRepository<Order, UUID> {

    Optional<Order> findByCustomerIdAndIdempotencyKey(UUID customerId, String idempotencyKey);

    @Query("""
            SELECT COUNT(o) FROM Order o
            WHERE o.riderId = :riderId
              AND o.status IN (
                  com.tomato.entity.OrderStatus.READY,
                  com.tomato.entity.OrderStatus.PICKED_UP)
            """)
    long countActiveOrdersByRiderId(@Param("riderId") UUID riderId);

    @Query("""
            SELECT o FROM Order o
            WHERE o.riderId = :riderId
              AND o.status IN (
                  com.tomato.entity.OrderStatus.READY,
                  com.tomato.entity.OrderStatus.PICKED_UP)
            ORDER BY o.readyAt ASC NULLS LAST, o.createdAt ASC
            """)
    List<Order> findActiveOrdersByRiderId(@Param("riderId") UUID riderId);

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

    @Query("""
            SELECT COUNT(o) FROM Order o
            WHERE o.status = com.tomato.entity.OrderStatus.READY
              AND o.riderId IS NULL
            """)
    long countUnassignedReadyOrders();

    @Query(value = """
            SELECT o.id FROM orders o
            WHERE o.status = 'READY'
              AND o.rider_id IS NULL
              AND NOT EXISTS (
                  SELECT 1 FROM delivery_offers d
                  WHERE d.order_id = o.id
                    AND d.status = 'PENDING'
              )
            ORDER BY o.ready_at ASC NULLS LAST, o.created_at ASC
            LIMIT :limit
            """, nativeQuery = true)
    List<UUID> findUnassignedReadyOrderIds(@Param("limit") int limit);
}
