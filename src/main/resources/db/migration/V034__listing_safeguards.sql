-- Do not rewrite prices or history. Existing outliers are visible to operators.
ALTER TABLE listings ADD CONSTRAINT ck_shipping_limit CHECK (shipping_fee <= 50000) NOT VALID;
CREATE INDEX idx_open_certificate ON listings(grading_company,grading_cert_number,seller_id)
    WHERE grading_cert_number IS NOT NULL AND status<>'DELETED';
CREATE TABLE certificate_reviews(
    listing_id uuid NOT NULL REFERENCES listings(id),
    other_listing_id uuid NOT NULL REFERENCES listings(id),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(listing_id,other_listing_id)
);
UPDATE users SET nickname='CardHub 사용자' WHERE nickname=email AND nickname LIKE '%@%';
