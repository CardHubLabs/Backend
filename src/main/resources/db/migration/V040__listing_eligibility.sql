-- Old orders keep the original quote. Changing state must not revalidate old freight.
ALTER TABLE listings DROP CONSTRAINT ck_shipping_limit;
CREATE FUNCTION check_new_shipping_fee() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.shipping_fee > 50000 AND (TG_OP='INSERT' OR NEW.shipping_fee IS DISTINCT FROM OLD.shipping_fee) THEN
        RAISE EXCEPTION 'shipping fee exceeds 50000' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER listing_freight BEFORE INSERT OR UPDATE OF shipping_fee ON listings
    FOR EACH ROW EXECUTE FUNCTION check_new_shipping_fee();

CREATE VIEW eligible_sellers AS
    SELECT u.id FROM users u JOIN seller_profiles p ON p.user_id=u.id
    WHERE u.status='ACTIVE' AND NOT u.shop_paused AND p.verified_at IS NOT NULL
      AND EXISTS (SELECT 1 FROM payout_accounts a WHERE a.seller_id=u.id
                  AND a.retired_at IS NULL AND a.verified_at IS NOT NULL);
CREATE VIEW eligible_listings AS
    SELECT l.id FROM listings l JOIN eligible_sellers s ON s.id=l.seller_id
    JOIN card_variants v ON v.id=l.card_variant_id JOIN cards c ON c.id=v.card_id
    WHERE l.moderation_status='CLEAR' AND l.shipping_fee<=50000 AND v.is_listable AND c.detail_status='READY';
CREATE OR REPLACE VIEW available_listings AS
    SELECT l.* FROM listings l JOIN eligible_listings e ON e.id=l.id WHERE l.status='ACTIVE';

ALTER TABLE certificate_reviews ADD COLUMN reviewed_at timestamptz,
    ADD COLUMN reviewed_by uuid REFERENCES users, ADD COLUMN reason varchar(500);
