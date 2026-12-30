CREATE TABLE shop_follows (
 user_id uuid REFERENCES users, seller_id uuid REFERENCES users, created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(user_id,seller_id), CHECK(user_id<>seller_id)
);
CREATE INDEX followed_shop ON shop_follows(seller_id,user_id);
CREATE TABLE favorite_languages (
 user_id uuid REFERENCES users,language text NOT NULL CHECK(language IN ('KO','EN','JA')),PRIMARY KEY(user_id,language)
);
ALTER TABLE reviews ADD COLUMN hidden_at timestamptz;
CREATE VIEW public_reviews AS SELECT r.* FROM reviews r JOIN orders o ON o.id=r.order_id
 WHERE r.hidden_at IS NULL AND o.status='CONFIRMED';
CREATE TABLE review_reports (
 review_id uuid REFERENCES reviews, reporter uuid REFERENCES users, reason varchar(500) NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(), resolved_at timestamptz, PRIMARY KEY(review_id,reporter)
);
ALTER TABLE offers ADD COLUMN initial_price bigint;
ALTER TABLE listings ADD COLUMN offers_enabled boolean NOT NULL DEFAULT true,
 ADD COLUMN min_offer_price bigint NOT NULL DEFAULT 500 CHECK(min_offer_price>=500);
CREATE INDEX idx_review_visible ON reviews(seller_id,buyer_id) WHERE hidden_at IS NULL;
CREATE INDEX idx_offer_outcome ON offers(buyer_id) WHERE accepted_at IS NOT NULL;
ALTER TABLE refunds ADD COLUMN decided_at timestamptz, ADD COLUMN completed_at timestamptz;
UPDATE refunds SET completed_at=updated_at WHERE status='APPROVED';
UPDATE refunds SET decided_at=updated_at WHERE status='FAILED' AND decision_reason IS NOT NULL;
