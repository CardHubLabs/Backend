ALTER TABLE seller_profiles DROP CONSTRAINT seller_profiles_seller_type_check;
ALTER TABLE seller_profiles ADD CONSTRAINT seller_kind CHECK (seller_type IN ('INDIVIDUAL','SOLE_TRADER'));
CREATE TABLE business_applications (
 verification_id uuid PRIMARY KEY, seller_id uuid NOT NULL REFERENCES users, business_ciphertext text NOT NULL,
 key_version varchar(64) NOT NULL, proof_ciphertext text NOT NULL, proof_key_version varchar(64) NOT NULL,
 submitted_at timestamptz NOT NULL DEFAULT now(), checked_by uuid REFERENCES users, checked_at timestamptz,
 checked_account uuid REFERENCES payout_accounts, CHECK(checked_by<>seller_id)
);
CREATE INDEX application_owner ON business_applications(seller_id,submitted_at);
-- Each purchase keeps its original disclosures even after the seller re-applies.
CREATE TABLE business_orders (
 order_id uuid PRIMARY KEY REFERENCES orders, verification_id uuid NOT NULL REFERENCES business_applications,
 policy_version text NOT NULL, withdrawal_days int NOT NULL CHECK (withdrawal_days>=7),
 supplied_at timestamptz, withdraw_until timestamptz
);
CREATE FUNCTION business_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO business_orders(order_id,verification_id,policy_version,withdrawal_days)
        SELECT NEW.id,p.verification_id,'KR-2027-01',7 FROM seller_profiles p
        WHERE p.user_id=NEW.seller_id AND p.seller_type='SOLE_TRADER';
    RETURN NEW;
END $$;
CREATE TRIGGER snapshot_business AFTER INSERT ON orders FOR EACH ROW EXECUTE FUNCTION business_snapshot();
CREATE FUNCTION business_period() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE business_orders SET supplied_at=NEW.delivered_at,
      withdraw_until=(((NEW.delivered_at AT TIME ZONE 'Asia/Seoul')::date+withdrawal_days+1)::timestamp AT TIME ZONE 'Asia/Seoul')
      WHERE order_id=NEW.order_id AND supplied_at IS NULL;
    RETURN NEW;
END $$;
CREATE TRIGGER record_supply AFTER UPDATE OF delivered_at ON shipments
 FOR EACH ROW WHEN (NEW.delivered_at IS NOT NULL) EXECUTE FUNCTION business_period();
ALTER TABLE support_tickets DROP CONSTRAINT support_tickets_category_check;
ALTER TABLE support_tickets ADD CONSTRAINT ticket_category CHECK(category IN
 ('FAKE','WRONG_ITEM','DAMAGED','NOT_SHIPPED','NOT_RECEIVED','LISTING','USER','OTHER','WITHDRAWAL'));
