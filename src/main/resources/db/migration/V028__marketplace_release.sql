-- Existing orders retain zero fees. Only newly created orders use the current policy.
ALTER TABLE orders
    ADD COLUMN fee_bps integer NOT NULL DEFAULT 0 CHECK (fee_bps BETWEEN 0 AND 10000),
    ADD COLUMN dispute_open boolean NOT NULL DEFAULT false,
    ADD COLUMN ship_by timestamptz,
    ADD COLUMN refund_origin varchar(24),
    ADD COLUMN refund_actor varchar(10) CHECK (refund_actor IN ('BUYER','SELLER','ADMIN'));
UPDATE orders o SET ship_by = coalesce(p.approved_at, o.updated_at) + interval '72 hours'
    FROM payments p WHERE o.id=p.order_id AND o.status='PAID';
UPDATE orders SET refund_origin='PAID', refund_actor='BUYER' WHERE status='REFUND_REQUESTED';
CREATE INDEX idx_orders_ship_by ON orders(ship_by) WHERE status='PAID';
-- Keep uk_order_items_source_offer for paid purchases. Cancelled reservations can share a quote.
ALTER TABLE order_items ADD COLUMN reserved_offer_id uuid REFERENCES offers(id),
    ADD COLUMN list_price bigint;
CREATE INDEX idx_order_items_reservation_offer ON order_items(reserved_offer_id) WHERE reserved_offer_id IS NOT NULL;
ALTER TABLE refunds ADD COLUMN attempt integer NOT NULL DEFAULT 1,
    ADD COLUMN decision_reason varchar(500);
ALTER TABLE notifications DROP CONSTRAINT ck_notifications_type;
ALTER TABLE notifications ADD CONSTRAINT ck_notifications_type CHECK (type IN (
    'PAYMENT_DONE','SALE_MADE','SHIPPED','CONFIRMED','AUTO_CONFIRM_NOTICE','OFFER_REPLY',
    'OFFER_EXPIRED','PRICE_ALERT','LISTING_ALERT','UNDERCUT','OFFER_RECEIVED','SHIPMENT_OVERDUE',
    'REFUND_RESULT','SETTLEMENT','SUPPORT_REPLY'));

CREATE TABLE seller_profiles (
    user_id uuid PRIMARY KEY REFERENCES users,
    seller_type varchar(12) NOT NULL CHECK (seller_type='INDIVIDUAL'),
    phone_ciphertext text NOT NULL,
    email_ciphertext text NOT NULL,
    key_version varchar(64) NOT NULL,
    verification_id uuid NOT NULL UNIQUE,
    requested_at timestamptz NOT NULL,
    verified_at timestamptz,
    verified_by uuid REFERENCES users,
    evidence_ref varchar(120),
    CHECK (verified_by IS NULL OR verified_by <> user_id)
);
CREATE TABLE payout_accounts (
    id uuid PRIMARY KEY,
    seller_id uuid NOT NULL REFERENCES seller_profiles(user_id),
    bank varchar(40) NOT NULL,
    account_ciphertext text NOT NULL,
    holder_ciphertext text NOT NULL,
    key_version varchar(64) NOT NULL,
    last_four char(4) NOT NULL,
    created_at timestamptz NOT NULL,
    retired_at timestamptz,
    verified_at timestamptz,
    verified_by uuid REFERENCES users,
    CHECK (verified_by IS NULL OR verified_by <> seller_id),
    UNIQUE (seller_id,id)
);
CREATE UNIQUE INDEX uk_current_account ON payout_accounts(seller_id) WHERE retired_at IS NULL;

CREATE TABLE settlements (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL UNIQUE REFERENCES orders,
    seller_id uuid NOT NULL REFERENCES users,
    account_id uuid,
    FOREIGN KEY (seller_id,account_id) REFERENCES payout_accounts(seller_id,id),
    goods bigint NOT NULL CHECK (goods >= 0),
    shipping bigint NOT NULL CHECK (shipping >= 0),
    fee bigint NOT NULL CHECK (fee BETWEEN 0 AND goods),
    amount bigint NOT NULL CHECK (amount=goods-fee+shipping),
    status varchar(24) NOT NULL CHECK(status IN ('SCHEDULED','HELD','PAID','REVERSED','RECOVERY_REQUIRED','RECOVERED')),
    paid_at timestamptz,
    payout_ref varchar(120) UNIQUE,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK (status <> 'PAID' OR (paid_at IS NOT NULL AND payout_ref IS NOT NULL AND account_id IS NOT NULL))
);
CREATE INDEX idx_settlement_seller ON settlements(seller_id,created_at DESC);
CREATE INDEX idx_settlement_status ON settlements(status,created_at DESC);
CREATE TABLE settlement_transactions (
    id uuid PRIMARY KEY,
    settlement_id uuid NOT NULL REFERENCES settlements,
    actor_id uuid REFERENCES users,
    action varchar(32) NOT NULL,
    amount bigint NOT NULL,
    reference varchar(120) UNIQUE,
    reason varchar(500),
    created_at timestamptz NOT NULL
);
CREATE INDEX idx_settlement_history ON settlement_transactions(settlement_id,created_at);

CREATE TABLE support_tickets (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users,
    order_id uuid REFERENCES orders,
    listing_id uuid REFERENCES listings,
    reported_user_id uuid REFERENCES users,
    category varchar(32) NOT NULL CHECK (category IN
        ('FAKE','WRONG_ITEM','DAMAGED','NOT_SHIPPED','NOT_RECEIVED','LISTING','USER','OTHER')),
    body varchar(2000) NOT NULL,
    status varchar(16) NOT NULL CHECK(status IN ('OPEN','RESOLVED')),
    dispute boolean NOT NULL,
    created_at timestamptz NOT NULL,
    resolved_at timestamptz,
    CHECK (NOT dispute OR order_id IS NOT NULL)
);
CREATE UNIQUE INDEX uk_open_dispute ON support_tickets(order_id) WHERE dispute AND status='OPEN';
CREATE INDEX idx_support_owner ON support_tickets(user_id,created_at DESC);
CREATE INDEX idx_support_inbox ON support_tickets(status,created_at DESC);
CREATE TABLE support_replies (
    id uuid PRIMARY KEY,
    ticket_id uuid NOT NULL REFERENCES support_tickets,
    actor_id uuid NOT NULL REFERENCES users,
    body varchar(2000) NOT NULL,
    created_at timestamptz NOT NULL
);
CREATE INDEX idx_support_replies_ticket ON support_replies(ticket_id,created_at);
CREATE TABLE admin_audit_logs (
    id uuid PRIMARY KEY,
    actor_id uuid NOT NULL REFERENCES users,
    action varchar(64) NOT NULL,
    target_id uuid NOT NULL,
    reason varchar(500),
    created_at timestamptz NOT NULL
);
CREATE INDEX idx_audit_target ON admin_audit_logs(target_id,created_at DESC);
CREATE INDEX idx_audit_recent ON admin_audit_logs(created_at DESC);
