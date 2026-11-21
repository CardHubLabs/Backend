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
    private static final String PUBLIC_TRADES = """
            AND excluded = false
            AND EXISTS (SELECT 1 FROM listings ml WHERE ml.id = trades.listing_id AND ml.moderation_status = 'CLEAR')
            """;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    public MarketSegments(JdbcTemplate jdbc, Clock clock) { this.jdbc=jdbc; this.clock=clock; }
    public record Segment(String condition, String gradingCompany, String grade, String label,
            Long recentPrice, Long average7d, Long median7d, Long average30d, Long median30d,
            Long average90d, Long median90d, Long activeLowestPrice, long volume30d,
            Long low30d, Long high30d, long activeCount, long photoCount, long freeShippingCount) {}

    public record HistoryPoint(LocalDate date, long price, long volume) {}
    public record History(LocalDate asOf, List<HistoryPoint> points) {}

    public History history(UUID variantId, String condition, String company, String grade, String label) {
        var now = clock.instant();
        var points = jdbc.query("""
                SELECT (occurred_at AT TIME ZONE 'Asia/Seoul')::date AS day,
                       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY price))::numeric)::bigint AS median,
                       count(*) AS volume
                FROM trades
                WHERE card_variant_id = ? AND occurred_at >= ? AND occurred_at <= ?
                  AND card_condition IS NOT DISTINCT FROM ? AND grading_company IS NOT DISTINCT FROM ?
                  AND grading_grade IS NOT DISTINCT FROM ? AND grading_label IS NOT DISTINCT FROM ?
                """ + PUBLIC_TRADES + """
                GROUP BY day ORDER BY day
                """, (rs, index) -> new HistoryPoint(rs.getObject("day", LocalDate.class), rs.getLong("median"), rs.getLong("volume")),
                variantId, Timestamp.from(now.minus(Duration.ofDays(90))), Timestamp.from(now), condition, company, grade, label);
        return new History(now.atZone(SEOUL).toLocalDate(), points);
    }
    public List<Segment> get(UUID variantId) {
        var now=clock.instant();
        return jdbc.query("""
            WITH sold AS (
                SELECT card_condition, grading_company, grading_grade, grading_label,
                    (array_agg(price ORDER BY occurred_at DESC,id DESC))[1] recent,
                    round(avg(price) FILTER(WHERE occurred_at >= ?))::bigint avg7,
                    round((percentile_cont(0.5) WITHIN GROUP(ORDER BY price) FILTER(WHERE occurred_at >= ?))::numeric)::bigint med7,
                    round(avg(price) FILTER(WHERE occurred_at >= ?))::bigint avg30,
                    round((percentile_cont(0.5) WITHIN GROUP(ORDER BY price) FILTER(WHERE occurred_at >= ?))::numeric)::bigint med30,
                    round(avg(price) FILTER(WHERE occurred_at >= ?))::bigint avg90,
                    round((percentile_cont(0.5) WITHIN GROUP(ORDER BY price) FILTER(WHERE occurred_at >= ?))::numeric)::bigint med90,
                    count(*) FILTER(WHERE occurred_at >= ?) volume,
                    min(price) FILTER (WHERE occurred_at >= ?) low30,
                    max(price) FILTER (WHERE occurred_at >= ?) high30
                FROM trades WHERE card_variant_id=?
                """ + PUBLIC_TRADES + """
                    AND (card_condition IS NOT NULL OR grading_company IS NOT NULL)
                GROUP BY card_condition,grading_company,grading_grade,grading_label
            ), asks AS (
                SELECT card_condition,grading_company,grading_grade,grading_label,min(price) lowest,count(*) active_count,
                    count(*) FILTER (WHERE EXISTS (SELECT 1 FROM listing_images i WHERE i.listing_id = listings.id)) photo_count,
                    count(*) FILTER (WHERE shipping_fee = 0) free_shipping_count
                FROM listings WHERE card_variant_id=? AND status='ACTIVE' AND moderation_status='CLEAR'
                GROUP BY card_condition,grading_company,grading_grade,grading_label
            )
            SELECT coalesce(s.card_condition,a.card_condition) cond,
                coalesce(s.grading_company,a.grading_company) company,
                coalesce(s.grading_grade,a.grading_grade) grade,
                coalesce(s.grading_label,a.grading_label) label,
                s.recent,s.avg7,s.med7,s.avg30,s.med30,s.avg90,s.med90,a.lowest,coalesce(s.volume,0) volume,
                s.low30,s.high30,coalesce(a.active_count,0) active_count,
                coalesce(a.photo_count,0) photo_count,coalesce(a.free_shipping_count,0) free_shipping_count
            FROM sold s FULL JOIN asks a
                ON coalesce(s.card_condition,'') = coalesce(a.card_condition,'')
                AND coalesce(s.grading_company,'') = coalesce(a.grading_company,'')
                AND coalesce(s.grading_grade,'') = coalesce(a.grading_grade,'')
                AND coalesce(s.grading_label,'') = coalesce(a.grading_label,'')
            ORDER BY cond NULLS LAST,company,grade,label
            """, (rs,n)->new Segment(rs.getString("cond"),rs.getString("company"),rs.getString("grade"),rs.getString("label"),
                rs.getObject("recent",Long.class),rs.getObject("avg7",Long.class),rs.getObject("med7",Long.class),
                rs.getObject("avg30",Long.class),rs.getObject("med30",Long.class),rs.getObject("avg90",Long.class),
                rs.getObject("med90",Long.class),rs.getObject("lowest",Long.class),rs.getLong("volume"),
                rs.getObject("low30",Long.class),rs.getObject("high30",Long.class),rs.getLong("active_count"),
                rs.getLong("photo_count"),rs.getLong("free_shipping_count")),
                Timestamp.from(now.minus(Duration.ofDays(7))),Timestamp.from(now.minus(Duration.ofDays(7))),
                Timestamp.from(now.minus(Duration.ofDays(30))),Timestamp.from(now.minus(Duration.ofDays(30))),
                Timestamp.from(now.minus(Duration.ofDays(90))),Timestamp.from(now.minus(Duration.ofDays(90))),
                Timestamp.from(now.minus(Duration.ofDays(30))),Timestamp.from(now.minus(Duration.ofDays(30))),
                Timestamp.from(now.minus(Duration.ofDays(30))),variantId,variantId);
    }
}
