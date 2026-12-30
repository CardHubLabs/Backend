package com.kant.cardhub.market.reference;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@Service
public class ReferencePriceStore {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final MeterRegistry metrics;
    public ReferencePriceStore(JdbcTemplate jdbc, Clock clock, MeterRegistry metrics) { this.jdbc=jdbc;this.clock=clock;this.metrics=metrics; }
    public boolean eligible(UUID card) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM catalog_interest WHERE card_id=? AND viewed_at>=?)
                OR EXISTS(SELECT 1 FROM card_variants v JOIN listings l ON l.card_variant_id=v.id
                    WHERE v.card_id=? AND l.status='ACTIVE' AND l.moderation_status='CLEAR')
                OR EXISTS(SELECT 1 FROM card_variants v JOIN favorites f ON f.card_variant_id=v.id WHERE v.card_id=?)
                OR EXISTS(SELECT 1 FROM tcgdex_cards WHERE card_id=? AND price_priority)
            """,Boolean.class,card,Timestamp.from(clock.instant().minus(Duration.ofDays(7))),card,card,card));
    }
    public void attempted(String provider) { metrics.counter("cardhub.reference_price.attempted","provider",provider).increment(); }
    public void put(UUID variant,String provider,String currency,String kind,String product,BigDecimal amount,
                    Instant sourceUpdated,String segment,String language) {
        if(amount==null || amount.compareTo(new BigDecimal("0.01"))<0 || amount.precision()-amount.scale()>14
                || !List.of("USD","EUR").contains(currency) || product==null || product.isBlank()) return;
        jdbc.update("""
            INSERT INTO reference_prices(variant_id,provider,currency,price_kind,product_id,amount,source_updated_at,fetched_at,segment,price_language)
            VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(variant_id,provider,price_kind,segment) DO UPDATE SET
            currency=EXCLUDED.currency,product_id=EXCLUDED.product_id,amount=EXCLUDED.amount,
            source_updated_at=EXCLUDED.source_updated_at,fetched_at=EXCLUDED.fetched_at,price_language=EXCLUDED.price_language
            """,variant,provider,currency,kind,product,amount,sourceUpdated==null?null:Timestamp.from(sourceUpdated),Timestamp.from(clock.instant()),segment,language);
        metrics.counter("cardhub.reference_price.matched","provider",provider).increment();
    }
    public void checked(UUID card) {
        jdbc.update("INSERT INTO reference_price_checks(card_id,checked_at) VALUES(?,?) ON CONFLICT(card_id) DO UPDATE SET checked_at=EXCLUDED.checked_at",card,Timestamp.from(clock.instant()));
    }
    public record Quote(String provider,String currency,String priceKind,String productId,BigDecimal amount,
            Instant sourceUpdatedAt,Instant fetchedAt,boolean stale,BigDecimal krwReference,LocalDate fxDate,String sourceName) {}
    public List<Quote> get(UUID variant) { return get(variant,"*"); }
    public List<Quote> get(UUID variant,String segment) {
        return jdbc.query("""
            SELECT p.*,fx.krw_rate,fx.rate_date,null AS source_name FROM reference_prices p
            JOIN card_variants v ON v.id=p.variant_id AND p.price_language=v.language
            JOIN cards src ON src.id=v.card_id AND src.detail_status<>'REVIEW'
            JOIN card_variants target ON target.id=?
            JOIN cards dest ON dest.id=target.card_id AND dest.detail_status<>'REVIEW'
            LEFT JOIN fx_rates fx ON fx.currency=p.currency
            WHERE (p.variant_id=? OR p.variant_id=(select official_id from verified_edition_sources where trading_id=?))
              AND NOT EXISTS(SELECT FROM blocked_printings b WHERE b.id IN (v.id,target.id))
              AND segment=? AND provider IN ('OPTCG','CARDMARKET','TCGGRAPH')
              AND source_updated_at<=current_timestamp ORDER BY provider,price_kind
            """,(rs,n)->quote(rs),variant,variant,variant,segment);
    }

    public java.util.Map<UUID,Quote> rawBatch(List<UUID> ids) {
        if (ids.isEmpty() || ids.size()>50 || ids.stream().anyMatch(java.util.Objects::isNull))
            throw new IllegalArgumentException("판본을 1~50개 지정해 주세요.");
        var result=new java.util.LinkedHashMap<UUID,Quote>();
        ids.forEach(id->result.put(id,null));
        jdbc.query("select * from raw_reference_quotes where target_id=any(cast(? as uuid[]))", rs->{
            result.put(rs.getObject("target_id",UUID.class),quote(rs));
        },(Object)ids.toArray(UUID[]::new));
        return result;
    }

    public Quote quote(ResultSet rs) throws SQLException {
        Instant fetched=rs.getTimestamp("fetched_at").toInstant();
        Instant source=rs.getTimestamp("source_updated_at")==null?null:rs.getTimestamp("source_updated_at").toInstant();
        String currency=rs.getString("currency"), provider=rs.getString("provider");
        BigDecimal amount=rs.getBigDecimal("amount"), rate=rs.getBigDecimal("krw_rate");
        Instant now=clock.instant();
        boolean stale="VERIFIED".equals(provider)
                ? source.isBefore(now.minus(Duration.ofDays(7)))
                : fetched.isBefore(now.minus(Duration.ofDays(1)))
                    || source!=null && source.isBefore(now.minus(Duration.ofDays(2)));
        BigDecimal krw="KRW".equals(currency) ? amount
                : rate==null ? null : amount.multiply(rate).setScale(0,RoundingMode.HALF_UP);
        return new Quote(provider,currency,rs.getString("price_kind"),rs.getString("product_id"),amount,
                source,fetched,stale,krw,rs.getObject("rate_date",LocalDate.class),rs.getString("source_name"));
    }
}
