package com.kant.cardhub.market.reference;

import com.kant.cardhub.listing.domain.CardCondition;
import com.kant.cardhub.listing.domain.Grading;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/** Only reference prices live here. Sales, asks and market statistics stay in MarketSegments. */
@Service
public class PriceGuide {
    private final JdbcTemplate db;
    private final ReferencePriceStore store;
    private final boolean graphEnabled;

    public PriceGuide(JdbcTemplate db, ReferencePriceStore store,
                      @Value("${cardhub.tcggraph.enabled:false}") boolean graphEnabled) {
        this.db=db;
        this.store=store;
        this.graphEnabled=graphEnabled;
    }

    // All four fields null means raw, condition unspecified. It never matches a specific condition.
    public record Key(String condition, String gradingCompany, String grade, String label) {
        public Key { if(gradingCompany!=null) label=Grading.canonicalLabel(gradingCompany,label); }
        String segment() {
            if (gradingCompany==null && grade==null && label==null)
                return condition==null ? "*" : CardCondition.valueOf(condition).name();
            if (condition!=null) throw new IllegalArgumentException("미감정 상태와 감정 등급을 함께 지정할 수 없습니다.");
            Grading.validateGrade(gradingCompany,grade);
            return gradingCompany+":"+grade+":"+(label==null ? "" : label.trim());
        }

        static Key parse(String segment) {
            if ("*".equals(segment)) return new Key(null,null,null,null);
            String[] parts=segment.split(":",3);
            if (parts.length==1) return new Key(segment,null,null,null);
            return new Key(null,parts[0],parts[1],parts[2].isEmpty()?null:parts[2]);
        }
    }
    public enum Status { PENDING, CHECKED, UNAVAILABLE, FAILED }
    public record Group(Key key, List<ReferencePriceStore.Quote> quotes) {}
    public record Guide(UUID variantId, Status rawStatus, Status gradedStatus, List<Group> segments) {}
    private record State(Status raw,Status graded) {}

    @Transactional(readOnly=true)
    public Guide get(UUID variant) {
        State state=db.queryForObject("""
                SELECT target_card.detail_status='REVIEW' OR source_card.detail_status='REVIEW'
                    OR EXISTS(SELECT FROM blocked_printings b WHERE b.id IN (v.id,target.id)) AS blocked, CASE
                    WHEN t.last_error IS NOT NULL OR (m.source='OPTCG' AND op.status='FAILED') THEN 'FAILED'
                    WHEN t.requested OR (m.source='OPTCG' AND op.status='RUNNING') THEN 'PENDING'
                    WHEN m.source IS NOT NULL AND checks.checked_at IS NOT NULL THEN 'CHECKED'
                    WHEN m.source='OPTCG' OR t.card_id IS NOT NULL THEN 'PENDING'
                    ELSE 'UNAVAILABLE' END,
                  CASE WHEN e.last_error='FETCH_FAILED' THEN 'FAILED'
                    WHEN e.checked_at IS NOT NULL THEN 'CHECKED'
                    WHEN e.variant_id IS NOT NULL AND ? THEN 'PENDING'
                    ELSE 'UNAVAILABLE' END
                FROM card_variants target
                LEFT JOIN verified_edition_sources source ON source.trading_id=target.id
                JOIN card_variants v ON v.id=coalesce(source.official_id,target.id)
                JOIN cards target_card ON target_card.id=target.card_id
                JOIN cards source_card ON source_card.id=v.card_id
                LEFT JOIN catalog_source_variants m ON m.variant_id=v.id AND m.source IN ('OPTCG','TCGDEX')
                LEFT JOIN tcgdex_cards t ON t.card_id=v.card_id AND t.language=v.language
                LEFT JOIN reference_price_checks checks ON checks.card_id=v.card_id
                LEFT JOIN external_printings e ON e.variant_id=target.id
                LEFT JOIN (SELECT status FROM catalog_sync_runs WHERE source='OPTCG' ORDER BY started_at DESC LIMIT 1) op
                    ON m.source='OPTCG'
                WHERE target.id=?
                """,(rs,n)->rs.getBoolean("blocked")?null:new State(Status.valueOf(rs.getString(2)),Status.valueOf(rs.getString(3))),graphEnabled,variant);
        if (state==null) return new Guide(variant,Status.UNAVAILABLE,Status.UNAVAILABLE,List.of());
        var bySegment=new LinkedHashMap<Key,List<ReferencePriceStore.Quote>>();
        db.query("""
                SELECT q.*,fx.krw_rate,fx.rate_date FROM (
                    SELECT p.segment,p.provider,p.price_kind,p.currency,p.amount,p.product_id,
                           p.source_updated_at,p.fetched_at,null AS source_name
                    FROM reference_prices p JOIN card_variants v ON p.variant_id=v.id AND p.price_language=v.language
                    WHERE (p.variant_id=? OR p.variant_id=(select official_id from verified_edition_sources where trading_id=?))
                      AND p.provider IN ('OPTCG','CARDMARKET','TCGGRAPH')
                      AND p.source_updated_at IS NOT NULL AND p.source_updated_at<=current_timestamp
                    UNION ALL
                    SELECT segment,'VERIFIED','VERIFIED',currency,amount,id::text,
                           price_date::timestamp AT TIME ZONE 'Asia/Seoul',verified_at,source_name
                    FROM verified_reference_prices WHERE retired_at IS NULL
                        AND (variant_id=? OR variant_id=(select official_id from verified_edition_sources where trading_id=?))
                ) q LEFT JOIN fx_rates fx ON fx.currency=q.currency
                ORDER BY q.segment,q.source_updated_at DESC NULLS LAST,q.provider
                """,rs->{
                    Key key=Key.parse(rs.getString("segment"));
                    bySegment.computeIfAbsent(key,k->new ArrayList<>()).add(store.quote(rs));
                },variant,variant,variant,variant);
        Status raw=state.raw();
        // An outage in the grading feed does not change the raw collection state.
        return new Guide(variant,raw,state.graded(),
                bySegment.entrySet().stream().map(e->new Group(e.getKey(),e.getValue())).toList());
    }
}
