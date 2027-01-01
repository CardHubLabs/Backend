CREATE TABLE withdrawal_requests (
    user_id uuid PRIMARY KEY REFERENCES users,
    requested_at timestamptz NOT NULL DEFAULT now(),
    next_check timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX withdrawal_check ON withdrawal_requests(next_check);

-- Viewer context is local to one authenticated read transaction, never to a pool connection.
CREATE FUNCTION viewer_can_see(other_user uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT nullif(current_setting('foil.viewer',true),'') IS NULL
        OR NOT members_blocked(nullif(current_setting('foil.viewer',true),'')::uuid,other_user)
$$;

ALTER VIEW available_listings RENAME TO listings_before_member_checks;
CREATE VIEW available_listings AS SELECT l.* FROM listings_before_member_checks l
    WHERE viewer_can_see(l.seller_id) AND NOT EXISTS(SELECT FROM withdrawal_requests w WHERE w.user_id=l.seller_id);
ALTER VIEW public_reviews RENAME TO reviews_before_member_checks;
CREATE VIEW public_reviews AS SELECT r.* FROM reviews_before_member_checks r
    WHERE viewer_can_see(r.buyer_id) AND viewer_can_see(r.seller_id);
ALTER VIEW active_bids RENAME TO bids_before_member_checks;
CREATE VIEW active_bids AS SELECT b.* FROM bids_before_member_checks b
    WHERE viewer_can_see(b.buyer_id) AND NOT EXISTS(SELECT FROM withdrawal_requests w WHERE w.user_id=b.buyer_id);

CREATE FUNCTION clean_up_mobile_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM withdrawal_requests WHERE user_id=NEW.id;
    DELETE FROM member_blocks WHERE owner_id=NEW.id OR blocked_id=NEW.id;
    DELETE FROM push_devices WHERE user_id=NEW.id;
    DELETE FROM push_preferences WHERE user_id=NEW.id;
    DELETE FROM mobile_grants WHERE login_user=NEW.id OR link_user=NEW.id;
    UPDATE apple_credentials SET revoke_after=now() WHERE user_id=NEW.id;
    RETURN NEW;
END $$;
CREATE TRIGGER mobile_identity_cleanup AFTER UPDATE OF status ON users
    FOR EACH ROW WHEN (NEW.status='WITHDRAWN' AND OLD.status<>NEW.status)
    EXECUTE FUNCTION clean_up_mobile_identity();
