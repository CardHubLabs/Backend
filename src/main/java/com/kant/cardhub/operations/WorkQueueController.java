package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.security.CurrentUserId;
import jakarta.validation.Valid;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
public class WorkQueueController {
    private final JdbcTemplate db;
    private final MarketAudit audit;
    @org.springframework.beans.factory.annotation.Value("${cardhub.push.enabled:false}")
    private boolean push;
    private final ReviewMode mode;
    private final com.kant.cardhub.payment.infrastructure.TossPaymentProperties payments;

    public enum WorkKind { UNSHIPPED, DELIVERY_DELAY, PAYMENT, REFUND, SUPPORT, RISK, FREIGHT, PRINTING, WATCH, PAYOUT, DELIVERY_EXCEPTION, REVIEW_REPORT, REPORT_OVERDUE, ITEM_REFUND, RECOVERY, VARIANT_REVIEW, CERT_WARNING, AD_REVIEW, AD_EXPIRING, WITHDRAWAL_OVERDUE }
    public record Queue(Map<String,Long> counts, List<Map<String,Object>> items, int page,List<Worker> workers) {}
    public record Worker(String name,java.time.Instant lastRanAt,int failed,int processed,int expectedEverySeconds,boolean stale) {}

    private static final String WORK = """
        select 'UNSHIPPED' as kind,id,id as order_id,ship_by as since from orders
            where status='PAID' and ship_by<now() and not dispute_open
        union all select 'AD_REVIEW',id,null,created_at from ad_inventory where status='REVIEW'
        union all select 'AD_EXPIRING',id,null,ends_at from ad_inventory
            where status='ACTIVE' and ends_at<=now()+interval '7 days'
        union all select 'WITHDRAWAL_OVERDUE',user_id,null,next_check from withdrawal_requests
            where next_check<now()-interval '30 minutes'
        union all select 'DELIVERY_DELAY',order_id,order_id,shipped_at from delayed_shipments
        union all select 'PAYMENT',p.id,p.order_id,p.created_at from payments p
            where p.status in ('UNKNOWN','CONFIRMING') and (p.manual_review_required or p.created_at<now()-interval '4 hours')
        union all select 'PAYMENT',o.id,o.id,o.reservation_expires_at from orders o
            where o.status='PAYMENT_PENDING' and o.reservation_expires_at<now()
              and not exists(select 1 from payments p where p.order_id=o.id)
        union all select 'REFUND',r.id,r.order_id,r.requested_at from refunds r
            where r.status='REQUESTED' or (r.status in ('UNKNOWN','PROCESSING') and
            (r.manual_review_required or r.updated_at<now()-interval '10 minutes'))
        union all select 'SUPPORT',id,order_id,last_message_at from support_activity
            where status='OPEN' and last_author_role<>'ADMIN'
        union all select 'RISK',r.order_id,r.order_id,r.opened_at from order_risk_reviews r
            join orders o on o.id=r.order_id where resolved_at is null and o.status not in ('REFUNDED','CANCELLED')
        union all select 'DELIVERY_EXCEPTION',s.id,s.order_id,s.updated_at from shipments s join orders o on o.id=s.order_id
            where s.status='EXCEPTION' and o.status='SHIPPED'
        union all select 'WATCH',order_id,order_id,created_at from trade_watch where reviewed_at is null
        union all select 'PAYOUT',s.id,s.order_id,s.created_at from payout_readiness s join orders o on o.id=s.order_id
            where ? and s.status='SCHEDULED' and s.claimed_by is null and s.account_matches
              and (not ? or not s.sync_required) and (?::uuid is null or ? not in (o.buyer_id,o.seller_id))
              and not exists(select 1 from payout_allocations a where a.settlement_id=s.id and a.active)
        union all select 'REVIEW_REPORT',review_id,null,min(created_at) from review_reports where resolved_at is null group by review_id
        union all select 'REPORT_OVERDUE',id,order_id,created_at from support_tickets
            where status='OPEN' and category in ('LISTING','USER') and created_at<=now()-interval '24 hours'
        union all select 'REPORT_OVERDUE',review_id,null,min(created_at) from review_reports
            where resolved_at is null and created_at<=now()-interval '24 hours' group by review_id
        union all select 'ITEM_REFUND',x.ticket_id,x.order_id,x.received_at from item_refunds x
            join order_returns r using(ticket_id) where r.status='RECEIVED' and x.state in ('REQUESTED','UNKNOWN','PROCESSING')
        union all select 'RECOVERY',ticket_id,order_id,completed_at from item_refunds where recovery_due>0 and recovered_at is null
        union all select 'CERT_WARNING',listing_id,null,checked_at from psa_warnings
        union all select 'FREIGHT',id,null,created_at from listings where shipping_fee>50000 and status<>'DELETED'
        union all select 'VARIANT_REVIEW',variant_id,null,created_at from printing_reviews where state='OPEN'
        union all select 'PRINTING',id,null,updated_at from cards where detail_status='REVIEW'
        """;

    ApiResponse<Queue> queue(WorkKind kind,int page) { return queue(null,kind,page); }

    @GetMapping("/work-queue")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public ApiResponse<Queue> queue(@CurrentUserId UUID actor,@RequestParam(required=false) WorkKind kind,@RequestParam(defaultValue="0") int page) {
        Map<String,Long> counts=new LinkedHashMap<>();
        for (var key:WorkKind.values()) counts.put(key.name(),0L);
        db.query("select kind,count(*) from ("+WORK+") w group by kind",rs->{
            counts.put(rs.getString(1),rs.getLong(2));
        },mode.allowTransfers(),"toss".equals(payments.provider()),actor,actor);
        var rows=db.queryForList("select w.*,case when w.kind='WATCH' then t.reasons end as reasons from ("+WORK+") w left join trade_watch t on w.order_id=t.order_id where (?::text is null or kind=?) order by since,kind,id limit 50 offset ?",
                mode.allowTransfers(),"toss".equals(payments.provider()),actor,actor,
                kind==null?null:kind.name(),kind==null?null:kind.name(),MarketAudit.offset(page));
        return ApiResponse.success(new Queue(counts,rows,page,db.query("""
                select name,expected_seconds,last_ran_at,failed,processed,stale
                from required_worker_health where name<>'device-push' or ?
                union all select name,expected_seconds,last_ran_at,failed,processed,
                     last_ran_at is null or last_ran_at<now()-interval '1 second'*3*expected_seconds
                from worker_health w where not exists(select from required_worker_health where name=w.name)
                order by name
                """,(r,n)->new Worker(r.getString("name"),r.getObject("last_ran_at",java.time.OffsetDateTime.class)==null?
                null:r.getTimestamp("last_ran_at").toInstant(),r.getInt("failed"),r.getInt("processed"),r.getInt("expected_seconds"),r.getBoolean("stale")),push)));
    }

    @PostMapping("/orders/{id}/watch-review")
    @Transactional
    public ApiResponse<Void> reviewWatch(@CurrentUserId UUID actor,@PathVariable UUID id,
                                         @Valid @RequestBody OperationsController.Reason input) {
        MarketAudit.changed(db.update("""
            update trade_watch t set reviewed_at=now(),reviewed_by=?,decision=? from orders o
            where t.order_id=o.id and o.id=? and t.reviewed_at is null and ? not in (o.seller_id,o.buyer_id)
            """,actor,input.reason(),id,actor));
        audit.record(actor,"WATCH_REVIEW",id,input.reason());
        return ApiResponse.empty();
    }

    @PostMapping("/orders/{id}/risk-review")
    @Transactional
    public ApiResponse<Void> resolve(@CurrentUserId UUID actor,@PathVariable UUID id,
                                     @Valid @RequestBody OperationsController.Reason decision) {
        MarketAudit.changed(db.update("""
            update order_risk_reviews r set resolved_at=now(),reviewed_by=?,decision=? from orders o
            where r.order_id=? and o.id=r.order_id and r.resolved_at is null
              and ? not in (o.buyer_id,o.seller_id) and not o.dispute_open
            """,actor,decision.reason(),id,actor));
        audit.record(actor,"ORDER_RISK_REVIEW",id,decision.reason());
        return ApiResponse.empty();
    }
}
