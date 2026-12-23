CREATE TABLE payment_events (
    event_id    VARCHAR(255)   PRIMARY KEY,
    order_id    UUID           NOT NULL REFERENCES orders(id),
    event_type  VARCHAR(64)    NOT NULL,
    amount      NUMERIC(10, 2) NOT NULL,
    received_at TIMESTAMPTZ    NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_payment_events_amount CHECK (amount > 0)
);

CREATE INDEX idx_payment_events_order_id ON payment_events(order_id);

