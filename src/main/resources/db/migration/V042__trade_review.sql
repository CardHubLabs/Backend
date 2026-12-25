ALTER TABLE notifications DROP CONSTRAINT ck_notifications_type;
ALTER TABLE notifications ADD CONSTRAINT ck_notifications_type CHECK (type IN (
    'PAYMENT_DONE','SALE_MADE','SHIPPED','CONFIRMED','AUTO_CONFIRM_NOTICE','OFFER_REPLY',
    'OFFER_EXPIRED','PRICE_ALERT','LISTING_ALERT','UNDERCUT','OFFER_RECEIVED','SHIPMENT_OVERDUE',
    'REFUND_RESULT','SETTLEMENT','SUPPORT_REPLY','SELLER_REVIEW','RETURN_UPDATE','DISPUTE_UPDATE',
    'DELIVERED','DELIVERY_DELAY','LISTING_MODERATION','REVIEW_RECEIVED'));
ALTER TABLE shipments ADD COLUMN delay_notified_at timestamptz;
CREATE INDEX idx_shipping_delay ON shipments(created_at) WHERE delivered_at IS NULL;
CREATE TABLE order_risk_reviews (
    order_id uuid PRIMARY KEY REFERENCES orders, cause varchar(40) NOT NULL,
    requested_by uuid NOT NULL REFERENCES users, opened_at timestamptz NOT NULL DEFAULT now(),
    reviewed_by uuid REFERENCES users, resolved_at timestamptz, decision varchar(500)
);
CREATE VIEW delayed_shipments AS
    SELECT s.order_id,s.created_at AS shipped_at FROM shipments s JOIN orders o ON o.id=s.order_id
    WHERE o.status='SHIPPED' AND s.delivered_at IS NULL AND s.created_at<=now()-interval '10 days';
CREATE INDEX idx_latest_reply ON support_replies(ticket_id,created_at DESC,id DESC);
CREATE VIEW support_activity AS
    SELECT t.*,coalesce(r.created_at,t.created_at) AS last_message_at,
        CASE WHEN r.actor_id IS NULL OR r.actor_id=t.user_id THEN 'REQUESTER'
             WHEN r.actor_id=o.seller_id THEN 'SELLER' ELSE 'ADMIN' END AS last_author_role,r.body AS reply
    FROM support_tickets t LEFT JOIN orders o ON o.id=t.order_id
    LEFT JOIN LATERAL (SELECT actor_id,created_at,body FROM support_replies WHERE ticket_id=t.id
                       ORDER BY created_at DESC,id DESC LIMIT 1) r ON true;
