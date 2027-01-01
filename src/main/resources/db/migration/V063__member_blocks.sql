CREATE TABLE member_blocks (
    owner_id uuid NOT NULL REFERENCES users,
    blocked_id uuid NOT NULL REFERENCES users,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(owner_id,blocked_id),
    CHECK(owner_id<>blocked_id)
);
CREATE INDEX member_blocks_reverse ON member_blocks(blocked_id,owner_id);
CREATE FUNCTION members_blocked(a uuid,b uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (SELECT 1 FROM member_blocks
       WHERE (owner_id=a AND blocked_id=b) OR (owner_id=b AND blocked_id=a))
$$;
