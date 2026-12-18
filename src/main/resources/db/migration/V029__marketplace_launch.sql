-- A declared edition is a trading identity, not a claim that we have a localized catalogue image.
ALTER TABLE card_variants ADD COLUMN seller_declared boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT ck_declared_anchor CHECK (NOT seller_declared OR english_variant_id IS NOT NULL);
ALTER TABLE listing_images ADD COLUMN side varchar(8) CHECK (side IN ('FRONT','BACK','EXTRA'));
CREATE UNIQUE INDEX uq_listing_side ON listing_images(listing_id,side) WHERE side IN ('FRONT','BACK');
ALTER TABLE upload_sessions ADD COLUMN content_hash varchar(64);
ALTER TABLE order_items ADD COLUMN language_snapshot varchar(2) CHECK (language_snapshot IN ('EN','JA','KO')),
    ADD COLUMN english_variant_snapshot uuid REFERENCES card_variants;
UPDATE order_items i SET language_snapshot=v.language,
    english_variant_snapshot=CASE WHEN v.language='EN' THEN v.id ELSE v.english_variant_id END
FROM card_variants v WHERE v.id=i.card_variant_id;

ALTER TABLE users ADD COLUMN shop_paused boolean NOT NULL DEFAULT false;
ALTER TABLE seller_profiles ADD COLUMN intro varchar(300), ADD COLUMN pause_reason varchar(150),
    ADD COLUMN rejected_at timestamptz, ADD COLUMN rejection_reason varchar(500);
CREATE TABLE seller_decisions (
    id uuid PRIMARY KEY, seller_id uuid NOT NULL REFERENCES users, verification_id uuid NOT NULL,
    account_id uuid NOT NULL REFERENCES payout_accounts, actor_id uuid NOT NULL REFERENCES users,
    decision varchar(12) NOT NULL CHECK (decision IN ('APPROVED','REJECTED')),
    reason varchar(500), created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(verification_id,account_id)
);
CREATE TABLE terms_acceptances (
    user_id uuid NOT NULL REFERENCES users, terms_version varchar(40) NOT NULL, accepted_at timestamptz NOT NULL,
    PRIMARY KEY(user_id,terms_version)
);
INSERT INTO terms_acceptances SELECT id,'legacy',terms_agreed_at FROM users WHERE terms_agreed_at IS NOT NULL;
CREATE TABLE saved_addresses (
    id uuid PRIMARY KEY, user_id uuid NOT NULL REFERENCES users, label varchar(10) NOT NULL,
    address_ciphertext text NOT NULL, key_version varchar(64) NOT NULL, is_default boolean NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_addresses_owner ON saved_addresses(user_id,created_at);
CREATE UNIQUE INDEX uq_default_address ON saved_addresses(user_id) WHERE is_default;

-- Public trades have one shared eligibility rule, including after confirmation.
CREATE VIEW public_trades AS
    SELECT t.* FROM trades t JOIN orders o ON o.id=t.order_id JOIN listings l ON l.id=t.listing_id
    WHERE NOT t.excluded AND l.moderation_status='CLEAR' AND NOT o.dispute_open AND o.status='CONFIRMED';
CREATE VIEW available_listings AS
    SELECT l.* FROM listings l JOIN users u ON u.id=l.seller_id
    WHERE l.status='ACTIVE' AND l.moderation_status='CLEAR' AND u.status='ACTIVE' AND NOT u.shop_paused;
CREATE INDEX idx_confirmed_buyer ON orders(buyer_id,confirmed_at) WHERE status='CONFIRMED';
CREATE INDEX idx_confirmed_seller ON orders(seller_id,confirmed_at) WHERE status='CONFIRMED';
CREATE INDEX idx_listings_certificate ON listings(grading_company,grading_cert_number)
    WHERE status IN ('ACTIVE','RESERVED') AND grading_cert_number IS NOT NULL;

ALTER TABLE price_alerts ADD COLUMN segment varchar(120) NOT NULL DEFAULT '*';
DROP INDEX uq_price_alerts_active_user_variant;
CREATE UNIQUE INDEX uq_price_alerts_active_segment ON price_alerts(user_id,card_variant_id,segment) WHERE active;
CREATE TABLE external_printings (
    variant_id uuid PRIMARY KEY REFERENCES card_variants, product_id varchar(160) NOT NULL UNIQUE,
    verified_by uuid NOT NULL REFERENCES users, next_check timestamptz NOT NULL DEFAULT now(),
    checked_at timestamptz, last_error varchar(60)
);
ALTER TABLE reference_prices ADD COLUMN segment varchar(120) NOT NULL DEFAULT '*';
ALTER TABLE reference_prices DROP CONSTRAINT reference_prices_pkey;
ALTER TABLE reference_prices ADD PRIMARY KEY(variant_id,provider,price_kind,segment);

CREATE TABLE support_evidence (
    id uuid PRIMARY KEY, ticket_id uuid NOT NULL REFERENCES support_tickets, owner_id uuid NOT NULL REFERENCES users,
    content_type varchar(20) NOT NULL, content bytea NOT NULL CHECK(octet_length(content) BETWEEN 1 AND 5242880),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_evidence_ticket ON support_evidence(ticket_id);
CREATE TABLE order_returns (
    ticket_id uuid PRIMARY KEY REFERENCES support_tickets, order_id uuid NOT NULL REFERENCES orders,
    status varchar(20) NOT NULL CHECK(status IN ('REQUESTED','APPROVED','SHIPPED','RECEIVED','REJECTED')),
    reason varchar(500) NOT NULL, decision_reason varchar(500), carrier_code varchar(40), tracking_number varchar(60),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_return_order ON order_returns(order_id);
ALTER TABLE settlements ADD COLUMN claimed_by uuid REFERENCES users, ADD COLUMN claimed_at timestamptz,
    ADD CONSTRAINT ck_payout_claim CHECK ((claimed_by IS NULL)=(claimed_at IS NULL));
CREATE TABLE provider_transactions (
    transaction_key varchar(200) PRIMARY KEY, order_no varchar(64) NOT NULL, amount bigint NOT NULL,
    status varchar(32) NOT NULL, occurred_at timestamptz NOT NULL
);
CREATE INDEX idx_provider_order ON provider_transactions(order_no);
CREATE TABLE reconciliation_days (
    day date PRIMARY KEY, checked_at timestamptz NOT NULL, transaction_count int NOT NULL
);
ALTER TABLE notifications DROP CONSTRAINT ck_notifications_type;
ALTER TABLE notifications ADD CONSTRAINT ck_notifications_type CHECK (type IN (
    'PAYMENT_DONE','SALE_MADE','SHIPPED','CONFIRMED','AUTO_CONFIRM_NOTICE','OFFER_REPLY',
    'OFFER_EXPIRED','PRICE_ALERT','LISTING_ALERT','UNDERCUT','OFFER_RECEIVED','SHIPMENT_OVERDUE',
    'REFUND_RESULT','SETTLEMENT','SUPPORT_REPLY','SELLER_REVIEW','RETURN_UPDATE','DISPUTE_UPDATE'));
