package com.kant.cardhub.market.reference;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.listing.domain.Grading;
import com.kant.cardhub.operations.MarketAudit;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

@Service
@RequiredArgsConstructor
public class PrintingPrices {
    private static final String PROVIDER="TCGGRAPH";
    private final JdbcTemplate db;
    private final ReferencePriceStore prices;
    private final MarketAudit audit;

    public record Target(UUID variant, String product, String language, String game) {}
    public record Link(UUID variantId, String productId, Instant checkedAt, String lastError,
                       String name, String language, String setName, String cardNumber, String versionType) {}

    public List<Link> links(int page) {
        return db.query("""
                select p.*, coalesce(c.name_ko,v.source_name,c.name) display_name, v.language,
                       s.name set_name,c.card_number,v.version_type
                from external_printings p join card_variants v on p.variant_id=v.id
                join cards c on c.id=v.card_id join card_sets s on s.id=c.card_set_id
                order by p.next_check,p.variant_id limit 50 offset ?
                """,(r,n)->
                new Link(r.getObject("variant_id",UUID.class),r.getString("product_id"),
                        r.getTimestamp("checked_at")==null?null:r.getTimestamp("checked_at").toInstant(),
                        r.getString("last_error"),r.getString("display_name"),r.getString("language"),
                        r.getString("set_name"),r.getString("card_number"),r.getString("version_type")),MarketAudit.offset(page));
    }

    @Transactional
    public void link(UUID actor, UUID variant, String product, String reason) {
        if (db.queryForList("select id from card_variants where id=? for update",UUID.class,variant).isEmpty())
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        if (product==null) {
            db.update("delete from external_printings where variant_id=?",variant);
        } else {
            db.update("""
                insert into external_printings(variant_id,product_id,verified_by) values(?,?,?)
                on conflict(variant_id) do update set product_id=excluded.product_id,verified_by=excluded.verified_by,
                    checked_at=null,next_check=now(),last_error=null
                """,variant,product,actor);
        }
        db.update("delete from reference_prices where variant_id=? and provider=?",variant,PROVIDER);
        audit.record(actor,product==null?"PRINTING_UNLINK":"PRINTING_LINK",variant,
                (product==null?"":product+" ")+reason);
    }

    // Claim one relevant product without keeping a DB transaction open during the HTTP call.
    @Transactional
    public Optional<Target> next() {
        return db.query("""
            with candidate as (
                select p.variant_id from external_printings p join card_variants v on v.id=p.variant_id
                left join card_variants en on en.id=v.english_variant_id
                where p.next_check<=now() and (
                    exists(select 1 from catalog_interest where card_id=coalesce(en.card_id,v.card_id)
                            and viewed_at>=now()-interval '7 days')
                    or exists(select 1 from tcgdex_cards where card_id=coalesce(en.card_id,v.card_id) and price_priority)
                    or exists(select 1 from available_listings where card_variant_id=v.id)
                    or exists(select 1 from favorites where card_variant_id=v.id))
                order by p.next_check,p.variant_id limit 1 for update of p skip locked
            ), leased as (
                update external_printings p set next_check=now()+interval '30 minutes'
                from candidate c where p.variant_id=c.variant_id returning p.variant_id,p.product_id
            )
            select v.id,l.product_id,v.language,g.code
            from leased l join card_variants v on v.id=l.variant_id
            join cards c on c.id=v.card_id join card_sets s on s.id=c.card_set_id join card_games g on g.id=s.game_id
            """,(r,n)->new Target(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getString(4)))
                .stream().findFirst();
    }

    public void failed(Target target) {
        db.update("""
            update external_printings set last_error='FETCH_FAILED',next_check=now()+interval '1 hour'
            where variant_id=? and product_id=?
            """,target.variant(),target.product());
    }

    @Transactional
    public void apply(Target target, JsonNode response) {
        if (db.queryForList("select variant_id from external_printings where variant_id=? and product_id=? for update",
                UUID.class,target.variant(),target.product()).isEmpty()) return;
        JsonNode card=response.path("data");
        String game=switch(target.game()) {
            case "POKEMON" -> "pokemon";
            case "ONE_PIECE" -> "one-piece";
            default -> throw new IllegalArgumentException("Unknown game");
        };
        if (!card.isObject() || !card.hasNonNull("id") || !card.hasNonNull("language") || !card.hasNonNull("game"))
            throw new IllegalArgumentException("Incomplete product");
        boolean matches=target.product().equals(card.path("id").asText()) && game.equals(card.path("game").asText())
                && target.language().equalsIgnoreCase(card.path("language").asText());
        JsonNode quotes=card.path("gradedPrices");
        if (matches && !quotes.isArray()) throw new IllegalArgumentException("Incomplete quotes");
        db.update("delete from reference_prices where variant_id=? and provider=?",target.variant(),PROVIDER);
        int count=0;
        if (matches) for (JsonNode row:quotes) {
            String grader=row.path("grader").asText("");
            String grade=row.path("grade").asText("");
            boolean raw="raw".equals(grader) && "ungraded".equals(grade);
            String company=grader.toUpperCase(Locale.ROOT);
            String label=row.path("label").asText("").trim();
            if (label.length()>50 || raw && !label.isEmpty()) continue;
            if (!raw) {
                // A pooled "any" grade has no matching grading company.
                try { Grading.validateGrade(company,grade); }
                catch (IllegalArgumentException unsupported) { continue; }
            }
            if (!"USD".equals(row.path("currency").asText()) || !row.path("price").isNumber()) continue;
            BigDecimal amount=row.path("price").decimalValue();
            if (amount.signum()<=0 || !row.hasNonNull("updatedAt")) continue;
            prices.put(target.variant(),PROVIDER,"USD",raw?"UNGRADED":"GRADED",target.product(),amount,
                    Instant.parse(row.path("updatedAt").asText()),raw?"*":company+":"+grade+":"+label,target.language());
            count++;
        }
        db.update("""
            update external_printings set checked_at=now(),next_check=now()+interval '12 hours',last_error=?
            where variant_id=?
            """,!matches?"IDENTITY_MISMATCH":count==0?"NO_QUOTE":null,target.variant());
    }
}
