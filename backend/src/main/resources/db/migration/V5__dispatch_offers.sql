CREATE TABLE delivery_offers (
    id           UUID        PRIMARY KEY,
    order_id     UUID        NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id     UUID        NOT NULL REFERENCES riders(id),
    status       VARCHAR(20) NOT NULL,
    expires_at   TIMESTAMPTZ NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    responded_at TIMESTAMPTZ,
    CONSTRAINT chk_delivery_offers_status
        CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'REJECTED', 'CANCELLED'))
);

-- At most one PENDING offer per order even under parallel dispatch workers.
CREATE UNIQUE INDEX uq_delivery_offers_one_pending_per_order
    ON delivery_offers (order_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_delivery_offers_status_expires_at
    ON delivery_offers (status, expires_at);

CREATE INDEX idx_delivery_offers_rider_status
    ON delivery_offers (rider_id, status);

CREATE INDEX idx_delivery_offers_order_rider
    ON delivery_offers (order_id, rider_id);
