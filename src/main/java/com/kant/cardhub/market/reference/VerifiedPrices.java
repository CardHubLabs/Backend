package com.kant.cardhub.market.reference;

import com.kant.cardhub.catalog.application.CatalogService;
import com.kant.cardhub.catalog.domain.CardLanguage;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.operations.MarketAudit;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class VerifiedPrices {
    private final JdbcTemplate db;
    private final CatalogService catalog;
    private final MarketAudit audit;
    private final Clock clock;

    public record Input(@Size(max=30) String condition, @Size(max=10) String gradingCompany,
                        @Size(max=10) String grade, @Size(max=50) String label,
                        @NotNull @Positive @Digits(integer=12,fraction=2) BigDecimal amount,
                        @NotNull @Pattern(regexp="KRW|USD|EUR") String currency,
                        @NotBlank @Size(max=120) String sourceName, @NotNull LocalDate priceDate,
                        UUID previousId) {}
    public record Entry(UUID id,PriceGuide.Key key,BigDecimal amount,String currency,String sourceName,LocalDate priceDate,UUID sourceVariantId) {}
    public record Review(UUID variantId,Boolean priority,List<Entry> entries) {}

    public record Row(UUID variantId, UUID englishVariantId, String name, String cardNumber, String setName,
                      CardLanguage language, String versionType, Entry price, boolean stale) {}
    public record Page(List<Row> items, int page, int size, boolean hasNext) {}

    @Transactional(readOnly=true)
    public Page list(int page,int size,boolean staleOnly) {
        if (page<0 || size<1 || size>100) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        var rows=db.query("""
            with active as (
                select *, price_date::timestamp at time zone 'Asia/Seoul' < ? as stale
                from verified_reference_prices where retired_at is null
            )
            select p.*,case when v.language='EN' then v.id else v.english_variant_id end anchor,
                   coalesce(c.name_ko,v.source_name,c.name) display_name,c.card_number,s.name set_name,
                   v.language,v.version_type
            from active p join card_variants v on v.id=p.variant_id join cards c on c.id=v.card_id
            join card_sets s on s.id=c.card_set_id
            where (not ? or p.stale) order by p.price_date,p.id limit ? offset ?
            """,(rs,n)->new Row(rs.getObject("variant_id",UUID.class),rs.getObject("anchor",UUID.class),
                rs.getString("display_name"),rs.getString("card_number"),rs.getString("set_name"),
                CardLanguage.valueOf(rs.getString("language")),rs.getString("version_type"),
                entry(rs),rs.getBoolean("stale")),
            Timestamp.from(clock.instant().minus(java.time.Duration.ofDays(7))),staleOnly,size+1,(long)page*size);
        return new Page(rows.stream().limit(size).toList(),page,size,rows.size()>size);
    }

    private static Entry entry(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Entry(rs.getObject("id",UUID.class),PriceGuide.Key.parse(rs.getString("segment")),
                rs.getBigDecimal("amount"),rs.getString("currency"),rs.getString("source_name"),
                rs.getObject("price_date",LocalDate.class),rs.getObject("variant_id",UUID.class));
    }

    @Transactional(readOnly=true)
    public Review review(UUID target,CardLanguage language) {
        var edition=catalog.variantEditions(target).stream().filter(v->v.language()==language).findFirst();
        UUID variant=edition.map(v->v.variantId()).orElse(null);
        Boolean priority=db.queryForList("""
                SELECT t.price_priority FROM tcgdex_cards t JOIN card_variants v ON t.card_id=v.card_id
                WHERE v.id=?
                """,Boolean.class,target).stream().findFirst().orElse(null);
        List<Entry> entries=db.query("""
                SELECT * FROM verified_reference_prices WHERE retired_at IS NULL AND (variant_id=?
                    OR variant_id=(select official_id from verified_edition_sources where trading_id=?))
                ORDER BY segment,variant_id
                """,(rs,n)->entry(rs),variant,variant);
        return new Review(variant,priority,entries);
    }

    @Transactional
    public UUID save(UUID actor,UUID target,CardLanguage language,Input input) {
        if (input.priceDate().isAfter(LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul"))))
                || input.priceDate().getYear()<1900 || ("KRW".equals(input.currency()) && input.amount().stripTrailingZeros().scale()>0))
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,"가격 기준일과 금액을 확인해 주세요. 원화는 정수만 가능합니다.");
        String segment=new PriceGuide.Key(input.condition(),input.gradingCompany(),input.grade(),input.label()).segment();
        // The target may be an existing local edition or its English anchor.
        var editions=catalog.variantEditions(target);
        var selected=editions.stream().filter(v->v.variantId().equals(target) || target.equals(v.officialVariantId()))
                .findFirst().orElseThrow(()->new BusinessException(ErrorCode.CONFLICT));
        UUID variant;
        if (selected.language()==language) {
            variant=selected.variantId();
            if(input.previousId()!=null && selected.officialVariantId()!=null && Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select 1 from verified_reference_prices r join verified_edition_sources s on s.official_id=r.variant_id
                    where s.trading_id=? and r.id=? and r.retired_at is null)
                    """,Boolean.class,variant,input.previousId()))) variant=selected.officialVariantId();
            catalog.requireListable(selected.variantId());
        } else {
            variant=catalog.tradingEdition(target,language);
        }
        db.queryForObject("SELECT id FROM card_variants WHERE id=? FOR UPDATE",UUID.class,variant);
        var active=db.queryForList("""
                SELECT id FROM verified_reference_prices WHERE variant_id=? AND segment=? AND retired_at IS NULL
                """,UUID.class,variant,segment);
        if (!java.util.Objects.equals(active.isEmpty()?null:active.getFirst(),input.previousId()))
            throw new BusinessException(ErrorCode.CONFLICT,"등록된 가격을 다시 확인하고 해당 등급의 수정 버튼을 눌러 주세요.");
        if (input.previousId()!=null) retire(actor,variant,input.previousId());
        db.update("""
                INSERT INTO verified_reference_prices(id,variant_id,segment,amount,currency,source_name,price_date,verified_at,verified_by)
                VALUES(?,?,?,?,?,?,?,?,?)
                """,UUID.randomUUID(),variant,segment,input.amount(),input.currency(),input.sourceName().trim(),input.priceDate(),
                Timestamp.from(clock.instant()),actor);
        audit.record(actor,input.previousId()==null?"PRICE_CREATE":"PRICE_UPDATE",variant,
                segment+" "+input.amount()+" "+input.currency()+" "+input.priceDate()+" "+input.sourceName().trim());
        return variant;
    }

    @Transactional
    public void remove(UUID actor,UUID variant,UUID id) {
        retire(actor,variant,id);
        audit.record(actor,"PRICE_REMOVE",variant,id.toString());
    }

    private void retire(UUID actor,UUID variant,UUID id) {
        MarketAudit.changed(db.update("""
                UPDATE verified_reference_prices SET retired_at=?,retired_by=?
                WHERE variant_id=? AND id=? AND retired_at IS NULL
                """,Timestamp.from(clock.instant()),actor,variant,id));
    }

    @Transactional
    public void prioritize(UUID actor,UUID target,boolean enabled) {
        MarketAudit.changed(db.update("""
                UPDATE tcgdex_cards t SET price_priority=? FROM card_variants v
                WHERE v.id=? AND v.card_id=t.card_id
                """,enabled,target));
        audit.record(actor,"PRICE_PRIORITY",target,Boolean.toString(enabled));
    }
}
