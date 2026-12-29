ALTER TABLE orders ADD COLUMN unpaid_cause varchar(40);
CREATE VIEW relistable AS
 SELECT l.id FROM listings l JOIN users u ON u.id=l.seller_id
 JOIN seller_profiles p ON p.user_id=u.id JOIN payout_accounts a ON a.seller_id=u.id
 JOIN card_variants v ON v.id=l.card_variant_id JOIN cards c ON c.id=v.card_id
 WHERE u.status='ACTIVE' AND p.verified_at IS NOT NULL AND a.retired_at IS NULL AND a.verified_at IS NOT NULL
 AND l.moderation_status='CLEAR' AND l.shipping_fee<=50000 AND v.is_listable AND c.detail_status='READY';
-- A pause affects public visibility only, not the underlying inventory state.
CREATE OR REPLACE VIEW eligible_listings AS
 SELECT r.id FROM relistable r JOIN listings l ON l.id=r.id JOIN users u ON u.id=l.seller_id WHERE NOT u.shop_paused;

CREATE FUNCTION reset_refund_notice() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE shipments SET auto_confirm_notice_sent_at=NULL,version=version+1,updated_at=now()
      WHERE order_id=NEW.id AND auto_confirm_notice_sent_at IS NOT NULL;
    RETURN NEW;
END $$;
CREATE TRIGGER new_notice_after_refund AFTER UPDATE OF status ON orders
 FOR EACH ROW WHEN (OLD.status='REFUND_REQUESTED' AND NEW.status='DELIVERED') EXECUTE FUNCTION reset_refund_notice();

CREATE TABLE worker_health (
 name text PRIMARY KEY, expected_seconds integer NOT NULL, last_ran_at timestamptz, failed integer NOT NULL DEFAULT 0,
 processed integer NOT NULL DEFAULT 0
);
INSERT INTO worker_health(name,expected_seconds) VALUES ('order-expiry',5),('payment-reconcile',30),
 ('refund-reconcile',30),('shipment-track',60),('auto-confirm-notice',60),('auto-confirm',60);
CREATE INDEX shipment_duplicates ON shipments(seller_id,carrier_code,tracking_number);
