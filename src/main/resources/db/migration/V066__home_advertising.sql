-- Direct banner contracts have no links to orders or seller payouts.
create table advertisers (
    id uuid primary key,
    brand varchar(80) not null,
    company varchar(120) not null,
    contact_ciphertext text not null,
    contact_key text not null,
    website text not null,
    note varchar(500) not null default '',
    enabled boolean not null default true,
    version bigint not null default 1,
    created_at timestamptz not null default now()
);
create table ad_creatives (
    id uuid primary key,
    media_type text not null check (media_type in ('image/jpeg','image/png')),
    pixels bytea not null check (octet_length(pixels) between 1 and 2097152),
    created_at timestamptz not null default now()
);
create table ad_campaigns (
    id uuid primary key,
    advertiser_id uuid not null references advertisers,
    renewed_from uuid references ad_campaigns,
    title varchar(120) not null,
    alternative varchar(180) not null,
    desktop_id uuid not null references ad_creatives,
    mobile_id uuid not null references ad_creatives,
    destination text not null,
    platforms text[] not null check (cardinality(platforms)>0 and
        platforms <@ array['WEB','MOBILE_WEB','IOS','ANDROID']::text[]),
    starts_at timestamptz not null,
    ends_at timestamptz not null check (ends_at>starts_at),
    amount_krw bigint not null check (amount_krw>0),
    payment text not null default 'PENDING' check (payment in ('PENDING','CONFIRMED','CANCELED')),
    confirmed_at timestamptz,
    lifecycle text not null default 'DRAFT' check (lifecycle in ('DRAFT','REVIEW','APPROVED','PAUSED','CANCELED')),
    approved_version bigint,
    version bigint not null default 1,
    created_at timestamptz not null default now(),
    check ((payment='CONFIRMED') = (confirmed_at is not null) or payment='CANCELED')
);
create index ad_period on ad_campaigns(ends_at,starts_at) where lifecycle='APPROVED' and payment='CONFIRMED';
create index ad_by_advertiser on ad_campaigns(advertiser_id);
create view ad_inventory as
    select c.*, a.brand, case
        when lifecycle='CANCELED' then 'CANCELED'
        when ends_at<=now() then 'ENDED'
        when lifecycle='DRAFT' then 'DRAFT'
        when lifecycle='REVIEW' or approved_version is distinct from a.version then 'REVIEW'
        when lifecycle='PAUSED' or not a.enabled then 'PAUSED'
        when starts_at>now() or payment<>'CONFIRMED' then 'SCHEDULED'
        else 'ACTIVE' end as status
    from ad_campaigns c join advertisers a on a.id=c.advertiser_id;
create table ad_campaign_history (
    campaign_id uuid not null references ad_campaigns,
    version bigint not null,
    actor_id uuid not null,
    action varchar(32) not null,
    reason varchar(250) not null,
    snapshot jsonb not null,
    created_at timestamptz not null default now(),
    primary key (campaign_id,version)
);
-- Each sequence is atomic across replicas and does not lock the next request until commit.
create sequence ad_web_cursor minvalue 0 start 0;
create sequence ad_mobile_web_cursor minvalue 0 start 0;
create sequence ad_ios_cursor minvalue 0 start 0;
create sequence ad_android_cursor minvalue 0 start 0;
create domain ad_platform as text check (value in ('WEB','MOBILE_WEB','IOS','ANDROID'));
-- A random single-delivery token is the only event identifier. No tracking cookie or IP.
create table ad_deliveries (
    token uuid primary key,
    campaign_id uuid not null references ad_campaigns,
    campaign_version bigint not null,
    platform ad_platform not null,
    issued_at timestamptz not null default now(),
    viewed_at timestamptz,
    clicked_at timestamptz
);
create index ad_expiration on ad_deliveries(issued_at);
create table ad_daily_stats (
    campaign_id uuid not null references ad_campaigns,
    day date not null,
    platform ad_platform not null,
    impressions bigint not null default 0,
    clicks bigint not null default 0,
    primary key (campaign_id,day,platform)
);
