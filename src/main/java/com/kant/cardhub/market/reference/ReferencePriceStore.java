package com.kant.cardhub.market.reference;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.math.RoundingMode;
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
            """,Boolean.class,card,Timestamp.from(clock.instant().minus(Duration.ofDays(7))),card,card));
    }
    public void attempted(String provider) { metrics.counter("cardhub.reference_price.attempted","provider",provider).increment(); }
    public void put(UUID variant,String provider,String currency,String kind,String product,BigDecimal amount,Instant sourceUpdated) {
        put(variant,provider,currency,kind,product,amount,sourceUpdated,"*");
    }
    public void put(UUID variant,String provider,String currency,String kind,String product,BigDecimal amount,Instant sourceUpdated,String segment) {
        if(amount==null||amount.signum()<=0||!List.of("USD","EUR").contains(currency)||product==null||product.isBlank()) return;
        jdbc.update("""
            INSERT INTO reference_prices(variant_id,provider,currency,price_kind,product_id,amount,source_updated_at,fetched_at,segment)
            VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(variant_id,provider,price_kind,segment) DO UPDATE SET
            currency=EXCLUDED.currency,product_id=EXCLUDED.product_id,amount=EXCLUDED.amount,
            source_updated_at=EXCLUDED.source_updated_at,fetched_at=EXCLUDED.fetched_at
            """,variant,provider,currency,kind,product,amount,sourceUpdated==null?null:Timestamp.from(sourceUpdated),Timestamp.from(clock.instant()),segment);
        metrics.counter("cardhub.reference_price.matched","provider",provider).increment();
    }
    public void checked(UUID card) {
        jdbc.update("INSERT INTO reference_price_checks(card_id,checked_at) VALUES(?,?) ON CONFLICT(card_id) DO UPDATE SET checked_at=EXCLUDED.checked_at",card,Timestamp.from(clock.instant()));
    }
    public record Quote(String provider,String currency,String priceKind,String productId,BigDecimal amount,
            Instant sourceUpdatedAt,Instant fetchedAt,boolean stale,BigDecimal krwReference,LocalDate fxDate) {}
    public List<Quote> get(UUID variant) { return get(variant,"*"); }
    public List<Quote> get(UUID variant,String segment) {
        return jdbc.query("""
            SELECT p.*,fx.krw_rate,fx.rate_date FROM reference_prices p LEFT JOIN fx_rates fx ON fx.currency=p.currency
            WHERE variant_id=? AND segment=? ORDER BY provider,price_kind
            """,(rs,n)->{
                Instant fetched=rs.getTimestamp("fetched_at").toInstant();
                Instant source=rs.getTimestamp("source_updated_at")==null?null:rs.getTimestamp("source_updated_at").toInstant();
                BigDecimal amount=rs.getBigDecimal("amount"),rate=rs.getBigDecimal("krw_rate");
                return new Quote(rs.getString("provider"),rs.getString("currency"),rs.getString("price_kind"),rs.getString("product_id"),amount,
                    source,fetched,fetched.isBefore(clock.instant().minus(Duration.ofDays(1)))
                        || source!=null&&source.isBefore(clock.instant().minus(Duration.ofDays(2))),
                    rate==null?null:amount.multiply(rate).setScale(0,RoundingMode.HALF_UP),rs.getObject("rate_date",LocalDate.class));
            },variant,segment);
    }
}
