CREATE TABLE orders (
    id              UUID             PRIMARY KEY,
    customer_id     UUID             NOT NULL REFERENCES users(id),
    restaurant_id   UUID             NOT NULL REFERENCES restaurants(id),
    rider_id        UUID                      REFERENCES riders(id),
    status          VARCHAR(20)      NOT NULL,
    payment_status  VARCHAR(20)      NOT NULL,
    total           NUMERIC(10, 2)   NOT NULL,
    delivery_lat    DOUBLE PRECISION NOT NULL,
    delivery_lng    DOUBLE PRECISION NOT NULL,
    idempotency_key VARCHAR(255)     NOT NULL,
    request_hash    VARCHAR(64)      NOT NULL,
    created_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    accepted_at     TIMESTAMPTZ,
    ready_at        TIMESTAMPTZ,
    picked_up_at    TIMESTAMPTZ,
    delivered_at    TIMESTAMPTZ,
    cancelled_at    TIMESTAMPTZ,
    CONSTRAINT uq_orders_customer_idempotency UNIQUE (customer_id, idempotency_key),
    CONSTRAINT chk_orders_status CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    CONSTRAINT chk_orders_payment_status CHECK (payment_status IN ('UNPAID', 'PAID')),
    CONSTRAINT chk_orders_total CHECK (total > 0),
    CONSTRAINT chk_orders_delivery_lat CHECK (delivery_lat BETWEEN -90 AND 90),
    CONSTRAINT chk_orders_delivery_lng CHECK (delivery_lng BETWEEN -180 AND 180)
);

CREATE INDEX idx_orders_status ON orders(status);
CREATE INDEX idx_orders_rider_id ON orders(rider_id);

CREATE TABLE order_items (
    id         UUID           PRIMARY KEY,
    order_id   UUID           NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    item_name  VARCHAR(200)   NOT NULL,
    quantity   INTEGER        NOT NULL,
    unit_price NUMERIC(10, 2) NOT NULL,
    CONSTRAINT chk_order_items_quantity CHECK (quantity >= 1),
    CONSTRAINT chk_order_items_unit_price CHECK (unit_price > 0)
);

CREATE INDEX idx_order_items_order_id ON order_items(order_id);
