ALTER TABLE orders ADD COLUMN unpaid_ended_at timestamptz;
CREATE INDEX idx_buyer_unpaid ON orders(buyer_id,unpaid_ended_at DESC) WHERE unpaid_ended_at IS NOT NULL;
CREATE INDEX idx_buyer_pending ON orders(buyer_id,seller_id) WHERE status='PAYMENT_PENDING';
