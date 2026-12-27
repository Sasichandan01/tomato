package com.tomato.service;

import com.tomato.repository.OrderRepository;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Updates offer states atomically in SQL. {@code UPDATE ... RETURNING order_id} ensures
 * each overdue offer is claimed once even if multiple schedulers run concurrently.
 */
@Service
public class OfferExpiryService {

    private static final String CANCEL_STALE_OFFERS_SQL = """
            UPDATE delivery_offers d
            SET status = 'CANCELLED', responded_at = ?
            FROM orders o
            WHERE d.order_id = o.id
              AND d.status = 'PENDING'
              AND (o.status <> 'READY' OR o.rider_id IS NOT NULL)
            """;

    private static final String EXPIRE_OVERDUE_OFFERS_SQL = """
            UPDATE delivery_offers
            SET status = 'EXPIRED', responded_at = ?
            WHERE status = 'PENDING'
              AND expires_at <= ?
            RETURNING order_id
            """;

    private final JdbcTemplate jdbcTemplate;
    private final OrderRepository orderRepository;
    private final Clock clock;

    @Autowired
    public OfferExpiryService(JdbcTemplate jdbcTemplate, OrderRepository orderRepository) {
        this(jdbcTemplate, orderRepository, Clock.systemUTC());
    }

    OfferExpiryService(JdbcTemplate jdbcTemplate, OrderRepository orderRepository, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.orderRepository = orderRepository;
        this.clock = clock;
    }

    @Transactional
    public int cancelStaleOffersForNonReadyOrders() {
        Timestamp now = Timestamp.from(clock.instant());
        return jdbcTemplate.update(CANCEL_STALE_OFFERS_SQL, now);
    }

    @Transactional
    public List<UUID> expireOverdueOffers() {
        Instant nowInstant = clock.instant();
        Timestamp now = Timestamp.from(nowInstant);
        List<UUID> orderIds = jdbcTemplate.query(
                EXPIRE_OVERDUE_OFFERS_SQL,
                (rs, rowNum) -> rs.getObject("order_id", UUID.class),
                now,
                now);
        return orderIds.stream().distinct().toList();
    }

    @Transactional(readOnly = true)
    public List<UUID> findUnassignedReadyOrderIds(int limit) {
        return findUnassignedReadyOrderIds(limit, 0);
    }

    @Transactional(readOnly = true)
    public List<UUID> findUnassignedReadyOrderIds(int limit, int offset) {
        return orderRepository.findUnassignedReadyOrderIds(limit, Math.max(0, offset));
    }
}
