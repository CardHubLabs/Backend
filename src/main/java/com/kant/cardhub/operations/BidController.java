package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.listing.domain.CardCondition;
import com.kant.cardhub.listing.domain.Grading;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class BidController {
    private final JdbcTemplate db;
    private final com.kant.cardhub.user.application.TradeAccess access;
    public record Request(@NotNull UUID variantId,CardCondition minCondition,String company,String grade,
                          @Size(max=50) String label,@Positive @Max(1000000000) long price) {}
    public record Bid(UUID id,UUID cardId,UUID variantId,String language,String minCondition,String company,
                      String grade,String label,long price,String status,Instant createdAt,Instant expiresAt) {}
    public record Top(long price,int count) {}

    private static String segment(CardCondition condition,String company,String grade,String label) {
        if(condition!=null) {
            if(company!=null || grade!=null || label!=null) throw new IllegalArgumentException("미감정 상태만 입력해 주세요.");
            return null;
        }
        Grading.validateGrade(company,grade);
        return Grading.canonicalLabel(company,label);
    }

    private List<Bid> bids(UUID buyer,UUID id,int offset) {
        return db.query("""
            select b.*,v.language,v.card_id,case when b.cancelled_at is not null then 'CANCELLED'
             when b.expires_at<=now() then 'EXPIRED' when a.id is null then 'PAUSED' else 'ACTIVE' end status
            from purchase_bids b join card_variants v on v.id=b.variant_id left join active_bids a on a.id=b.id
            where b.buyer_id=? and (?::uuid is null or b.id=?) order by b.created_at desc,b.id limit 50 offset ?
            """,(r,n)->new Bid(r.getObject("id",UUID.class),r.getObject("card_id",UUID.class),
                r.getObject("variant_id",UUID.class),r.getString("language"),r.getString("min_condition"),
                r.getString("company"),r.getString("grade"),r.getString("label"),r.getLong("price"),
                r.getString("status"),r.getTimestamp("created_at").toInstant(),r.getTimestamp("expires_at").toInstant()),
                buyer,id,id,offset);
    }

    @PostMapping("/bids")
    @Transactional
    public ApiResponse<Bid> create(@CurrentUserId UUID buyer,@RequestBody @Valid Request input) {
        String label=segment(input.minCondition(),input.company(),input.grade(),input.label());
        String condition=Objects.toString(input.minCondition(),null);
        if(db.queryForList("select id from users where id=? and status='ACTIVE' for update",buyer).isEmpty())
            throw new BusinessException(ErrorCode.FORBIDDEN);
        access.requireOpen(buyer);
        if(Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from active_bids where buyer_id=? and variant_id=?
                and (min_condition,company,grade,label) is not distinct from (?,?,?,?))
            """,Boolean.class,buyer,input.variantId(),condition,input.company(),input.grade(),label)))
            throw new BusinessException(ErrorCode.CONFLICT,"같은 조건의 희망가를 먼저 취소해 주세요.");
        var id=UUID.randomUUID();
        MarketAudit.changed(db.update("""
            insert into purchase_bids(id,buyer_id,variant_id,min_condition,company,grade,label,price)
            select ?,?,v.id,?,?,?,?,? from card_variants v join cards c on c.id=v.card_id
            where v.id=? and v.is_listable and c.detail_status='READY'
            """,id,buyer,condition,input.company(),input.grade(),label,input.price(),input.variantId()));
        return ApiResponse.success(bids(buyer,id,0).getFirst());
    }

    @GetMapping("/cards/{id}/bids/top")
    public ApiResponse<Top> top(@PathVariable UUID id,@RequestParam UUID variantId,
            @RequestParam(required=false) CardCondition minCondition,@RequestParam(required=false) String company,
            @RequestParam(required=false) String grade,@RequestParam(required=false) String label) {
        String key=segment(minCondition,company,grade,label);
        return ApiResponse.success(db.queryForObject("""
            select max(price),count(*) from active_bids where card_id=? and variant_id=?
              and (min_condition,company,grade,label) is not distinct from (?,?,?,?)
            """,(r,n)->r.getInt(2)==0?null:new Top(r.getLong(1),r.getInt(2)),id,variantId,
                Objects.toString(minCondition,null),company,grade,key));
    }

    @GetMapping("/users/me/bids")
    public ApiResponse<List<Bid>> mine(@CurrentUserId UUID buyer,@RequestParam(defaultValue="0") int page) {
        if(page<0 || page>100000) throw new IllegalArgumentException();
        return ApiResponse.success(bids(buyer,null,page*50));
    }

    @PostMapping("/bids/{id}/cancel")
    @Transactional
    public ApiResponse<Void> cancel(@CurrentUserId UUID buyer,@PathVariable UUID id) {
        MarketAudit.changed(db.update("""
            update purchase_bids set cancelled_at=coalesce(cancelled_at,now()) where id=? and buyer_id=? and expires_at>now()
            """,id,buyer));
        return ApiResponse.empty();
    }
}
