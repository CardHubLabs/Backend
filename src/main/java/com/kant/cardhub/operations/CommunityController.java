package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.notification.domain.NotificationType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.*;
import com.kant.cardhub.catalog.domain.CardLanguage;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class CommunityController {
    private final JdbcTemplate db;
    private final MarketAudit audit;
    private final com.kant.cardhub.order.application.OrderApplicationService orders;
    @org.springframework.beans.factory.annotation.Value("${cardhub.fee-waived-until:}")
    private String waiverEnd;
    @org.springframework.beans.factory.annotation.Value("${cardhub.seller-review-days:0}")
    private int estimatedDays;
    private final CheckoutPolicy checkout;
    private final ReviewMode mode;

    public record SellingPolicy(int feeBps,boolean feeWaived,String feeWaivedUntil,Integer reviewBusinessDays,
                                boolean checkoutEnabled,boolean testMode,boolean businessEnabled,
                                boolean identityRequired,boolean consentRequired,java.util.List<String> checkoutBlockers) {}
    @GetMapping("/selling-policy")
    public ApiResponse<SellingPolicy> policy() {
        return ApiResponse.success(new SellingPolicy(orders.feesWaived()?0:500,orders.feesWaived(),
                waiverEnd.isBlank()?null:waiverEnd,estimatedDays<=0?null:estimatedDays,!checkout.blocked(),mode.active(),
                checkout.businessEnabled(),checkout.identityRequired(),checkout.consentRequired(),checkout.blockers()));
    }

    public record Settings(boolean offersEnabled,@Min(500) long minOfferPrice,@Min(0) long version) {}
    @PatchMapping("/listings/{id}/offer-settings")
    @Transactional
    public ApiResponse<Void> settings(@CurrentUserId UUID user,@PathVariable UUID id,@Valid @RequestBody Settings input) {
        MarketAudit.changed(db.update("""
            update listings set offers_enabled=?,min_offer_price=?,version=version+1,updated_at=now()
            where id=? and seller_id=? and version=? and price>=? and status in ('ACTIVE','HIDDEN') and moderation_status='CLEAR'
            """,input.offersEnabled(),input.minOfferPrice(),id,user,input.version(),input.minOfferPrice()));
        return ApiResponse.empty();
    }

    @PostMapping("/reviews/{id}/reports")
    @Transactional
    public ApiResponse<Void> report(@CurrentUserId UUID user,@PathVariable UUID id,
                                    @Valid @RequestBody OperationsController.Reason input) {
        MarketAudit.changed(db.update("""
            insert into review_reports(review_id,reporter,reason)
            select id,?,? from public_reviews where id=? and buyer_id<>? on conflict do nothing
            """,user,input.reason(),id,user));
        return ApiResponse.empty();
    }

    @GetMapping("/admin/review-reports")
    public ApiResponse<List<Map<String,Object>>> reports(@RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(db.queryForList("""
            select t.*,r.content,r.hidden_at from review_reports t join reviews r on t.review_id=r.id
            order by t.resolved_at nulls first,t.created_at,t.review_id limit 50 offset ?
            """,MarketAudit.offset(page)));
    }

    public record Moderation(boolean hidden,@NotBlank @Size(max=500) String reason) {}
    @PostMapping("/admin/reviews/{id}/moderation")
    @Transactional
    public ApiResponse<Void> moderate(@CurrentUserId UUID actor,@PathVariable UUID id,@Valid @RequestBody Moderation request) {
        MarketAudit.changed(db.update("""
            update reviews set hidden_at=case when ? then now() end,version=version+1,updated_at=now()
            where id=? and ? not in (seller_id,buyer_id)
            """,request.hidden(),id,actor));
        db.update("update review_reports set resolved_at=now() where review_id=? and resolved_at is null",id);
        audit.record(actor,request.hidden()?"REVIEW_HIDE":"REVIEW_RESTORE",id,request.reason());
        return ApiResponse.empty();
    }

    public record Languages(@NotNull @Size(max=3) Set<@NotNull CardLanguage> languages) {}
    @PutMapping("/users/me/favorite-languages")
    @Transactional
    public ApiResponse<Void> languages(@CurrentUserId UUID user,@Valid @RequestBody Languages settings) {
        db.update("delete from favorite_languages where user_id=?",user);
        for(var lang:settings.languages()) db.update("insert into favorite_languages values(?,?)",user,lang.name());
        return ApiResponse.empty();
    }

    public record Read(@NotBlank @Size(max=40) String referenceType,@NotNull UUID referenceId,
                       @NotEmpty Set<@NotNull NotificationType> types,@NotNull Instant until) {}
    @PostMapping("/notifications/read")
    public ApiResponse<Integer> read(@CurrentUserId UUID user,@Valid @RequestBody Read read) {
        return ApiResponse.success(db.update("""
            update notifications set read_at=now() where user_id=? and reference_type=? and reference_id=?
             and type=any(string_to_array(?,',')) and created_at<=least(?,now()) and read_at is null
            """,user,read.referenceType(),read.referenceId(),String.join(",",read.types().stream().map(Enum::name).toList()),
            java.sql.Timestamp.from(read.until())));
    }

    @PostMapping("/support/{id}/withdraw")
    @Transactional
    public ApiResponse<Void> withdraw(@CurrentUserId UUID user,@PathVariable UUID id) {
        MarketAudit.changed(db.update("""
            update support_tickets set status='RESOLVED',resolved_at=now()
            where id=? and user_id=? and status='OPEN' and not dispute and order_id is null
              and not exists(select 1 from order_returns where ticket_id=?)
            """,id,user,id));
        audit.record(user,"SUPPORT_WITHDRAW",id,"문의 철회");
        return ApiResponse.empty();
    }

    @GetMapping("/admin/shipments/duplicates")
    public ApiResponse<List<Map<String,Object>>> duplicates(@RequestParam(defaultValue="0") int page) {
        var rows=db.queryForList("""
            select carrier_code,tracking_number,string_agg(order_id::text,',' order by created_at) as orders,
                count(distinct seller_id) seller_count from shipments group by carrier_code,tracking_number
            having count(*)>1 order by max(created_at) desc limit 50 offset ?
            """,MarketAudit.offset(page));
        for(var row:rows) row.put("orders",List.of(row.get("orders").toString().split(",")));
        return ApiResponse.success(rows);
    }
}
