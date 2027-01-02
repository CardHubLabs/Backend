package com.kant.cardhub.advertising;

import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AdDelivery {
    public enum Platform { WEB, MOBILE_WEB, IOS, ANDROID }
    public record Banner(UUID token, String label, String advertiser, String alternative,
                         String desktopUrl, String mobileUrl, String destination) {}
    private final JdbcTemplate db;
    private final Set<Platform> enabled;

    public AdDelivery(JdbcTemplate db, @Value("${FOIL_AD_PLATFORMS:}") Set<Platform> enabled) {
        this.db = db;
        this.enabled = enabled;
    }

    public boolean enabled() { return !enabled.isEmpty(); }
    String[] platforms() { return enabled.stream().map(Enum::name).toArray(String[]::new); }

    @Transactional(timeout=2)
    public Banner issue(Platform platform) {
        if (!enabled.contains(platform)) return null;
        // The enum selects a fixed sequence. Consume one position per request, not per candidate row.
        String cursor = "ad_"+platform.name().toLowerCase(java.util.Locale.ROOT)+"_cursor";
        UUID token = UUID.randomUUID();
        return db.query("""
            with rotation as (select nextval(?::regclass) as position), eligible as (
                select id,version,brand,alternative,desktop_id,mobile_id,destination,
                       row_number() over(order by id)-1 as ordinal,count(*) over() as total
                from ad_inventory where status='ACTIVE' and ?=any(platforms)
            ), issued as (
                insert into ad_deliveries(token,campaign_id,campaign_version,platform)
                select ?,id,version,? from eligible cross join rotation where ordinal=mod(rotation.position,total) returning campaign_id
            )
            select brand,alternative,desktop_id,mobile_id,destination
            from eligible join issued on campaign_id=id
            """, (rs,n) -> new Banner(token,"광고",rs.getString(1),rs.getString(2),
                "/api/v1/ads/creatives/"+rs.getString(3),"/api/v1/ads/creatives/"+rs.getString(4),
                rs.getString(5)), cursor,platform.name(),token,platform.name()).stream().findFirst().orElse(null);
    }

    @Transactional(timeout=2)
    public void record(UUID token, boolean click) {
        if (!enabled()) return;
        // A click before the visibility callback counts as one view. Attribute both to the first view's KST day.
        var rows = db.queryForList("""
            select d.campaign_id,d.platform,d.viewed_at is null as first_view,
                   (coalesce(d.viewed_at,now()) at time zone 'Asia/Seoul')::date as day
            from ad_deliveries d join ad_inventory c on c.id=d.campaign_id and c.version=d.campaign_version
            where token=? and d.issued_at>now()-interval '15 minutes' and c.status='ACTIVE'
              and d.clicked_at is null and (? or d.viewed_at is null) for update of d
            """, token,click);
        if (rows.isEmpty()) return;
        var row = rows.getFirst();
        if (!enabled.contains(Platform.valueOf((String)row.get("platform")))) return;
        db.update("""
            update ad_deliveries set viewed_at=coalesce(viewed_at,now()),
                  clicked_at=case when ? then now() end where token=?
            """,click,token);
        db.update("""
            insert into ad_daily_stats(campaign_id,day,platform,impressions,clicks) values(?,?,?,?,?)
            on conflict (campaign_id,day,platform) do update set
                impressions=ad_daily_stats.impressions+excluded.impressions,clicks=ad_daily_stats.clicks+excluded.clicks
            """,row.get("campaign_id"),row.get("day"),row.get("platform"),
                Boolean.TRUE.equals(row.get("first_view")) ? 1 : 0,click ? 1 : 0);
    }
}
