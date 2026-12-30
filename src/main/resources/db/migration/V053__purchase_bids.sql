CREATE TABLE purchase_bids (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(), buyer_id uuid NOT NULL REFERENCES users,
    variant_id uuid NOT NULL REFERENCES card_variants, min_condition varchar(32),
    company varchar(12), grade varchar(12), label varchar(50),
    price bigint NOT NULL CHECK(price BETWEEN 1 AND 1000000000),
    created_at timestamptz NOT NULL DEFAULT now(), expires_at timestamptz NOT NULL DEFAULT now()+interval '7 days',
    cancelled_at timestamptz, CHECK ((min_condition IS NOT NULL AND company IS NULL AND grade IS NULL AND label IS NULL)
           OR (min_condition IS NULL AND company IS NOT NULL AND grade IS NOT NULL))
);
CREATE INDEX bid_match ON purchase_bids(variant_id,expires_at,price) WHERE cancelled_at IS NULL;
CREATE INDEX bid_owner ON purchase_bids(buyer_id,created_at DESC);
CREATE VIEW active_bids AS SELECT b.*,v.language,v.card_id FROM purchase_bids b
    JOIN users u ON u.id=b.buyer_id JOIN card_variants v ON v.id=b.variant_id JOIN cards c ON c.id=v.card_id
    WHERE b.cancelled_at IS NULL AND b.expires_at>now() AND u.status='ACTIVE' AND v.is_listable AND c.detail_status='READY';
