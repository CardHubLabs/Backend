create table privacy_acceptances (
    user_id uuid not null references users,
    privacy_version varchar(40) not null,
    accepted_at timestamptz not null default now(),
    primary key (user_id,privacy_version)
);
create table identity_verifications (
    id uuid primary key,
    user_id uuid not null references users,
    provider varchar(40) not null,
    challenge_hash text,
    created_at timestamptz not null default now(),
    expires_at timestamptz not null,
    status text not null check(status in ('PENDING','VERIFIED','FAILED','EXPIRED','REVOKED')),
    verified_at timestamptz,
    valid_until timestamptz,
    check ((status='PENDING')=(challenge_hash is not null)),
    check (status<>'VERIFIED' or (verified_at is not null and valid_until>verified_at))
);
create unique index one_pending_identity on identity_verifications(user_id) where status='PENDING';
create index identity_by_user on identity_verifications(user_id,created_at desc);
-- An identity decision does not follow changes to the birth date or withdrawal of the profile.
create function invalidate_identity_on_profile_change() returns trigger language plpgsql as $$
begin
    if new.birth_date is distinct from old.birth_date or new.status='WITHDRAWN' then
        update identity_verifications set status='REVOKED',challenge_hash=null
        where user_id=new.id and status in ('PENDING','VERIFIED');
    end if;
    return new;
end $$;
create trigger invalidate_profile_identity after update of status,birth_date on users
    for each row execute function invalidate_identity_on_profile_change();

-- Preserve referenced evidence IDs and operator decisions when the retention window expires.
alter table support_evidence alter column content drop not null,
    add column purged_at timestamptz,
    add constraint evidence_tombstone check ((content is null)=(purged_at is not null));
