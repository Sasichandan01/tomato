ALTER TABLE orders
    ADD COLUMN batch_id UUID;

CREATE INDEX idx_orders_batch_id
    ON orders (batch_id)
    WHERE batch_id IS NOT NULL;
