CREATE TABLE push_devices (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users,
    family_id uuid NOT NULL,
    platform varchar(12) NOT NULL CHECK(platform IN ('IOS','ANDROID')),
    token_hash varchar(64) UNIQUE NOT NULL,
    ciphertext text NOT NULL, key_version varchar(128) NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(user_id,family_id)
);
CREATE TABLE push_preferences (
    user_id uuid PRIMARY KEY REFERENCES users,
    trades boolean NOT NULL DEFAULT true, support boolean NOT NULL DEFAULT true,
    prices boolean NOT NULL DEFAULT false, listings boolean NOT NULL DEFAULT false,
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE push_outbox (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    notification_id uuid NOT NULL REFERENCES notifications ON DELETE CASCADE,
    device_id uuid NOT NULL REFERENCES push_devices ON DELETE CASCADE,
    attempts int NOT NULL DEFAULT 0,
    next_attempt timestamptz NOT NULL DEFAULT now(),
    status varchar(16) NOT NULL DEFAULT 'READY' CHECK(status IN ('READY','SENT','FAILED','SKIPPED')),
    last_error varchar(40), created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(notification_id,device_id)
);
CREATE INDEX push_work ON push_outbox(next_attempt,id) WHERE status='READY';

CREATE FUNCTION push_enabled(recipient uuid, kind text) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT CASE
        WHEN kind='PRICE_ALERT' THEN coalesce(p.prices,false)
        WHEN kind IN ('LISTING_ALERT','UNDERCUT') THEN coalesce(p.listings,false)
        WHEN kind IN ('SUPPORT_REPLY','RETURN_UPDATE','DISPUTE_UPDATE') THEN coalesce(p.support,true)
        ELSE coalesce(p.trades,true)
    END FROM users u LEFT JOIN push_preferences p ON p.user_id=u.id
    WHERE u.id=recipient AND u.role='USER' AND u.status<>'WITHDRAWN'
$$;

-- Also captures notifications written by bulk SQL in the same transaction.
CREATE FUNCTION enqueue_device_push() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO push_outbox(notification_id,device_id)
    SELECT NEW.id,d.id FROM push_devices d
     WHERE d.user_id=NEW.user_id AND push_enabled(NEW.user_id,NEW.type)
       AND EXISTS (SELECT FROM auth_sessions s WHERE s.user_id=d.user_id AND s.family_id=d.family_id
           AND s.revoked_at IS NULL AND s.expires_at>now())
    ON CONFLICT DO NOTHING;
    RETURN NEW;
END $$;
CREATE TRIGGER notification_push AFTER INSERT ON notifications FOR EACH ROW EXECUTE FUNCTION enqueue_device_push();

CREATE FUNCTION detach_push_device() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM push_devices WHERE user_id=NEW.user_id AND family_id=NEW.family_id;
    RETURN NEW;
END $$;
CREATE TRIGGER end_session_push AFTER UPDATE OF revoked_at ON auth_sessions
FOR EACH ROW WHEN (NEW.revoked_at IS NOT NULL AND NEW.replaced_by_session_id IS NULL)
EXECUTE FUNCTION detach_push_device();
