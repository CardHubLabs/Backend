ALTER TABLE cards ADD COLUMN detail_status VARCHAR(20) NOT NULL DEFAULT 'READY'
    CHECK (detail_status IN ('INDEXED','PENDING','READY','REVIEW'));
ALTER TABLE cards ADD COLUMN image_url VARCHAR(1000);
ALTER TABLE cards ADD COLUMN thumbnail_url VARCHAR(1000);
UPDATE cards c SET image_url = v.image_url,
    thumbnail_url = CASE WHEN v.image_url LIKE 'https://assets.tcgdex.net/%'
        THEN regexp_replace(v.image_url, '/high[.](png|webp|jpg)$', '/low.webp') ELSE v.image_url END
FROM (SELECT DISTINCT ON (card_id) card_id, image_url FROM card_variants WHERE image_url IS NOT NULL ORDER BY card_id, created_at, id) v
WHERE c.id = v.card_id;
ALTER TABLE tcgdex_cards ADD COLUMN requested BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE tcgdex_cards ADD COLUMN details_fetched_at TIMESTAMPTZ;
UPDATE tcgdex_cards SET details_fetched_at = (SELECT updated_at FROM cards WHERE id = card_id) WHERE card_id IS NOT NULL;
CREATE TABLE catalog_interest (card_id UUID PRIMARY KEY REFERENCES cards(id), viewed_at TIMESTAMPTZ NOT NULL);

ALTER TABLE listings ALTER COLUMN card_condition DROP NOT NULL;
ALTER TABLE order_items ALTER COLUMN card_condition_snapshot DROP NOT NULL;
ALTER TABLE trades ADD COLUMN card_condition VARCHAR(40);
ALTER TABLE listings ADD COLUMN grading_company VARCHAR(10), ADD COLUMN grading_grade VARCHAR(10), ADD COLUMN grading_label VARCHAR(50), ADD COLUMN grading_cert_number VARCHAR(30);
ALTER TABLE order_items ADD COLUMN grading_company VARCHAR(10), ADD COLUMN grading_grade VARCHAR(10), ADD COLUMN grading_label VARCHAR(50), ADD COLUMN grading_cert_number VARCHAR(30);
ALTER TABLE trades ADD COLUMN grading_company VARCHAR(10), ADD COLUMN grading_grade VARCHAR(10), ADD COLUMN grading_label VARCHAR(50), ADD COLUMN grading_cert_number VARCHAR(30);
UPDATE trades t SET card_condition = oi.card_condition_snapshot FROM order_items oi WHERE oi.id = t.order_item_id;
ALTER TABLE listings ADD CONSTRAINT ck_listing_grading CHECK (
 (grading_company IS NULL AND grading_grade IS NULL AND grading_label IS NULL AND grading_cert_number IS NULL AND card_condition IS NOT NULL)
 OR (grading_company IS NOT NULL AND grading_company IN ('PSA','BGS','CGC','SGC') AND grading_grade IS NOT NULL AND card_condition IS NULL));
ALTER TABLE order_items ADD CONSTRAINT ck_order_item_grading CHECK (
 (grading_company IS NULL AND grading_grade IS NULL AND grading_label IS NULL AND grading_cert_number IS NULL AND card_condition_snapshot IS NOT NULL)
 OR (grading_company IS NOT NULL AND grading_company IN ('PSA','BGS','CGC','SGC') AND grading_grade IS NOT NULL AND card_condition_snapshot IS NULL));
CREATE INDEX idx_trades_segment ON trades(card_variant_id,card_condition,grading_company,grading_grade,grading_label,occurred_at) WHERE excluded=false;
CREATE INDEX idx_listings_segment ON listings(card_variant_id,card_condition,grading_company,grading_grade,grading_label) WHERE status='ACTIVE' AND moderation_status='CLEAR';

CREATE TABLE reference_prices (
 variant_id UUID NOT NULL REFERENCES card_variants(id), provider VARCHAR(30) NOT NULL,
 currency VARCHAR(3) NOT NULL CHECK (currency IN ('USD','EUR')), price_kind VARCHAR(30) NOT NULL,
 product_id VARCHAR(500) NOT NULL, amount NUMERIC(20,6) NOT NULL CHECK(amount>0),
 source_updated_at TIMESTAMPTZ, fetched_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY(variant_id,provider,price_kind));
CREATE TABLE reference_price_checks (card_id UUID PRIMARY KEY REFERENCES cards(id), checked_at TIMESTAMPTZ NOT NULL);
CREATE TABLE fx_rates (currency VARCHAR(3) PRIMARY KEY, krw_rate NUMERIC(24,10) NOT NULL CHECK(krw_rate>0), rate_date DATE NOT NULL, fetched_at TIMESTAMPTZ NOT NULL);
ALTER TABLE upload_sessions ADD COLUMN thumbnail_storage_key VARCHAR(500);
ALTER TABLE listing_images ADD COLUMN thumbnail_storage_key VARCHAR(500);
UPDATE tcgdex_cards SET next_fetch_at=LEAST(next_fetch_at,CURRENT_TIMESTAMP);
CREATE INDEX idx_tcgdex_requested ON tcgdex_cards(next_fetch_at) WHERE requested=true;

UPDATE market_price_stats SET recent_price=NULL,average_7d=NULL,median_7d=NULL,average_30d=NULL,median_30d=NULL,average_90d=NULL,median_90d=NULL,active_lowest_price=NULL;
