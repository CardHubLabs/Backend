package com.kant.cardhub.market.application;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

/** Prices are calculated only within the same physical variant and seller-specified condition or grading. */
@Service
public class MarketSegments {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private final JdbcTemplate jdbc;
    private final Clock clock;
    public MarketSegments(JdbcTemplate jdbc, Clock clock) { this.jdbc=jdbc; this.clock=clock; }
    public record Segment(String condition, String gradingCompany, String grade, String label,
            Long recentPrice, Long average7d, Long median7d, Long average30d, Long median30d,
            Long average90d, Long median90d, Long activeLowestPrice, long volume30d,
            Long low30d, Long high30d, long activeCount, long photoCount, long freeShippingCount,long volume7d,long volume90d,long excludedCount30d) {}

    public record HistoryPoint(LocalDate date, long price, long volume) {}
    public record History(LocalDate asOf, List<HistoryPoint> points) {}

    public History history(UUID variantId, String condition, String company, String grade, String label) {
        var now = clock.instant();
        var points = jdbc.query("""
                SELECT (occurred_at AT TIME ZONE 'Asia/Seoul')::date AS day,
                       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY price))::numeric)::bigint AS median,
                       count(*) AS volume
                FROM public_trades
                WHERE card_variant_id = ? AND occurred_at >= ? AND occurred_at <= ?
                  AND card_condition IS NOT DISTINCT FROM ? AND grading_company IS NOT DISTINCT FROM ?
                  AND grading_grade IS NOT DISTINCT FROM ? AND grading_label IS NOT DISTINCT FROM ?
                GROUP BY day ORDER BY day
                """, (rs, index) -> new HistoryPoint(rs.getObject("day", LocalDate.class), rs.getLong("median"), rs.getLong("volume")),
                variantId, Timestamp.from(now.atZone(SEOUL).toLocalDate().minusDays(89).atStartOfDay(SEOUL).toInstant()), Timestamp.from(now), condition, company, grade, label);
        return new History(now.atZone(SEOUL).toLocalDate(), points);
    }
    public List<Segment> get(UUID variantId) {
        return batch(List.of(variantId)).get(variantId);
    }

    private record Row(UUID variantId,Segment segment) {}

    public java.util.Map<UUID,List<Segment>> batch(List<UUID> ids) {
        if (ids==null || ids.isEmpty() || ids.size()>50 || ids.stream().anyMatch(java.util.Objects::isNull))
            throw new IllegalArgumentException("판본은 한 번에 1~50개까지 조회할 수 있습니다.");
        var result=new java.util.LinkedHashMap<UUID,List<Segment>>();
        ids.forEach(id->result.putIfAbsent(id,new java.util.ArrayList<>()));
        var keys=result.keySet().toArray(UUID[]::new);
        var now=clock.instant();
        var rows=jdbc.query("""
            WITH observations AS (
                SELECT t.*,p.id IS NOT NULL visible FROM trades t LEFT JOIN public_trades p ON p.id=t.id
                WHERE t.card_variant_id=any(cast(? as uuid[])) and t.occurred_at<=?
                  and (p.id is not null or t.occurred_at>=?)
            ), sold AS (
                SELECT card_variant_id,card_condition, grading_company, grading_grade, grading_label,
                    (array_agg(price ORDER BY occurred_at DESC,id DESC) filter(where visible))[1] recent,
                    count(*) filter(where visible and occurred_at>=?) volume7,
                    count(*) filter(where visible and occurred_at>=?) volume90,
                    count(*) filter(where not visible) excluded30,
                    round(avg(price) FILTER(WHERE visible and occurred_at >= ?))::bigint avg7,
                    round((percentile_cont(0.5) WITHIN GROUP(ORDER BY price) FILTER(WHERE visible and occurred_at >= ?))::numeric)::bigint med7,
                    round(avg(price) FILTER(WHERE visible and occurred_at >= ?))::bigint avg30,
                    round((percentile_cont(0.5) WITHIN GROUP(ORDER BY price) FILTER(WHERE visible and occurred_at >= ?))::numeric)::bigint med30,
                    round(avg(price) FILTER(WHERE visible and occurred_at >= ?))::bigint avg90,
                    round((percentile_cont(0.5) WITHIN GROUP(ORDER BY price) FILTER(WHERE visible and occurred_at >= ?))::numeric)::bigint med90,
                    count(*) FILTER(WHERE visible and occurred_at >= ?) volume,
                    min(price) FILTER (WHERE visible and occurred_at >= ?) low30,
                    max(price) FILTER (WHERE visible and occurred_at >= ?) high30
                FROM observations WHERE (card_condition IS NOT NULL OR grading_company IS NOT NULL)
                GROUP BY card_variant_id,card_condition,grading_company,grading_grade,grading_label
            ), asks AS (
                SELECT card_variant_id,card_condition,grading_company,grading_grade,grading_label,min(price) lowest,count(*) active_count,
                    count(*) FILTER (WHERE EXISTS (SELECT 1 FROM listing_images i WHERE i.listing_id = listings.id)) photo_count,
                    count(*) FILTER (WHERE shipping_fee = 0) free_shipping_count
                FROM available_listings listings WHERE card_variant_id=any(cast(? as uuid[]))
                GROUP BY card_variant_id,card_condition,grading_company,grading_grade,grading_label
            )
            SELECT coalesce(s.card_variant_id,a.card_variant_id) variant_id,coalesce(s.card_condition,a.card_condition) cond,
                coalesce(s.grading_company,a.grading_company) company,
                coalesce(s.grading_grade,a.grading_grade) grade,
                coalesce(s.grading_label,a.grading_label) label,
                s.volume7,s.volume90,s.excluded30,s.recent,s.avg7,s.med7,s.avg30,s.med30,s.avg90,s.med90,a.lowest,coalesce(s.volume,0) volume,
                s.low30,s.high30,coalesce(a.active_count,0) active_count,
                coalesce(a.photo_count,0) photo_count,coalesce(a.free_shipping_count,0) free_shipping_count
            FROM sold s FULL JOIN asks a
                ON s.card_variant_id=a.card_variant_id AND coalesce(s.card_condition,'') = coalesce(a.card_condition,'')
                AND coalesce(s.grading_company,'') = coalesce(a.grading_company,'')
                AND coalesce(s.grading_grade,'') = coalesce(a.grading_grade,'')
                AND coalesce(s.grading_label,'') = coalesce(a.grading_label,'')
            ORDER BY cond NULLS LAST,company,grade,label
            """, (rs,n)->new Row(rs.getObject("variant_id",UUID.class),new Segment(rs.getString("cond"),rs.getString("company"),rs.getString("grade"),rs.getString("label"),
                rs.getObject("recent",Long.class),rs.getObject("avg7",Long.class),rs.getObject("med7",Long.class),
                rs.getObject("avg30",Long.class),rs.getObject("med30",Long.class),rs.getObject("avg90",Long.class),
                rs.getObject("med90",Long.class),rs.getObject("lowest",Long.class),rs.getLong("volume"),
                rs.getObject("low30",Long.class),rs.getObject("high30",Long.class),rs.getLong("active_count"),
                rs.getLong("photo_count"),rs.getLong("free_shipping_count"),
                rs.getLong("volume7"),rs.getLong("volume90"),rs.getLong("excluded30"))),
                keys,Timestamp.from(now),Timestamp.from(now.minus(Duration.ofDays(30))),
                Timestamp.from(now.minus(Duration.ofDays(7))),Timestamp.from(now.minus(Duration.ofDays(90))),
                Timestamp.from(now.minus(Duration.ofDays(7))),Timestamp.from(now.minus(Duration.ofDays(7))),
                Timestamp.from(now.minus(Duration.ofDays(30))),Timestamp.from(now.minus(Duration.ofDays(30))),
                Timestamp.from(now.minus(Duration.ofDays(90))),Timestamp.from(now.minus(Duration.ofDays(90))),
                Timestamp.from(now.minus(Duration.ofDays(30))),Timestamp.from(now.minus(Duration.ofDays(30))),
                Timestamp.from(now.minus(Duration.ofDays(30))),keys);
        rows.forEach(row->result.get(row.variantId()).add(row.segment()));
        return result;
    }
}
