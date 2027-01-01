ALTER TABLE social_accounts DROP CONSTRAINT ck_social_accounts_provider;
ALTER TABLE social_accounts ADD CONSTRAINT ck_social_accounts_provider CHECK (provider IN ('GOOGLE','KAKAO','NAVER','APPLE'));

ALTER TABLE auth_sessions ADD COLUMN family_id uuid, ADD COLUMN platform varchar(12) NOT NULL DEFAULT 'WEB',
    ADD COLUMN authenticated_at timestamptz;
UPDATE auth_sessions SET family_id=id, authenticated_at=created_at;
ALTER TABLE auth_sessions ALTER COLUMN family_id SET NOT NULL, ALTER COLUMN authenticated_at SET NOT NULL;
CREATE INDEX auth_session_family ON auth_sessions(user_id, family_id) WHERE revoked_at IS NULL;

CREATE TABLE mobile_grants (
    ticket_hash varchar(64) PRIMARY KEY,
    platform varchar(12) NOT NULL CHECK (platform IN ('IOS','ANDROID','WEB')),
    provider varchar(16) NOT NULL,
    challenge varchar(43) NOT NULL,
    client_state varchar(128) NOT NULL,
    link_user uuid REFERENCES users,
    opened_at timestamptz,
    code_hash varchar(64) UNIQUE,
    subject varchar(255),
    login_user uuid REFERENCES users,
    apple_token text,
    key_version varchar(128),
    expires_at timestamptz NOT NULL
);
CREATE INDEX mobile_grant_expiry ON mobile_grants(expires_at);
CREATE TABLE apple_credentials (
    user_id uuid PRIMARY KEY REFERENCES users,
    ciphertext text NOT NULL, key_version varchar(128) NOT NULL,
    revoke_after timestamptz, retries integer NOT NULL DEFAULT 0
);
