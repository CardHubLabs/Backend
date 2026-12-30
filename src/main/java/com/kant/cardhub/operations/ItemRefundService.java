package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.notification.application.NotificationCommand;
import com.kant.cardhub.notification.application.NotificationService;
import com.kant.cardhub.notification.domain.NotificationType;
import com.kant.cardhub.operations.ItemRefundController.Result;
import com.kant.cardhub.payment.application.port.PaymentGateway;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class ItemRefundService {
    private final JdbcTemplate db;
    private final MarketAudit audit;
    private final NotificationService notifications;
    private final PaymentGateway gateway;
    private final TransactionTemplate tx;

    UUID lockOrder(UUID ticket,UUID actor) {
        return db.query("""
            select o.id from orders o join item_refunds x on x.order_id=o.id
            where x.ticket_id=? and ? not in(o.buyer_id,o.seller_id) for update of o
            """,(r,n)->r.getObject(1,UUID.class),ticket,actor).stream().findFirst()
            .orElseThrow(()->new BusinessException(ErrorCode.FORBIDDEN));
    }

    PaymentGateway.ItemCancel prepare(UUID actor,UUID ticket,String reason) {
        UUID order=lockOrder(ticket,actor);
        if("APPROVED".equals(db.queryForObject("select state from item_refunds where ticket_id=?",String.class,ticket))) return null;
        if(Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from settlements where order_id=? and claimed_by is not null)
                or exists(select 1 from refunds where order_id=? and status<>'FAILED')
            """,Boolean.class,order,order))) throw conflict();
        MarketAudit.changed(db.update("""
            update item_refunds x set state='PROCESSING',started_at=now(),next_lookup_at=null,lookup_count=0,actor_id=?
            from order_returns r join orders o on o.id=r.order_id
            where r.ticket_id=x.ticket_id and r.status='RECEIVED' and o.dispute_open and x.ticket_id=?
              and (x.state in ('REQUESTED','UNKNOWN') or (x.state='PROCESSING' and x.started_at<now()-interval '2 minutes'))
              and x.amount+x.remaining=o.total_amount-(select coalesce(sum(amount),0) from item_refunds y
                  where y.order_id=o.id and y.state='APPROVED')
            """,actor,ticket));
        audit.record(actor,"ITEM_REFUND_REQUEST",ticket,reason);
        return command(ticket);
    }

    private PaymentGateway.ItemCancel command(UUID ticket) {
        return db.queryForObject("""
            select p.payment_key,p.toss_order_id,p.amount,x.amount,x.remaining from item_refunds x
            join payments p on p.order_id=x.order_id join orders o on o.id=p.order_id
            where x.ticket_id=? and p.status='APPROVED' and p.amount=o.total_amount and p.toss_order_id=o.order_no
            """,(r,n)->new PaymentGateway.ItemCancel(r.getString(1),r.getString(2),r.getLong(3),
                r.getLong(4),r.getLong(5),ticket.toString()),ticket);
    }

    Result finish(UUID actor,UUID ticket,PaymentGateway.ItemReceipt receipt) {
        UUID order=lockOrder(ticket,actor);
        var row=db.queryForMap("""
            select x.state,x.goods,x.shipping,x.remaining,o.buyer_id,o.seller_id,o.order_no,o.fee_bps
            from item_refunds x join orders o on o.id=x.order_id where x.ticket_id=? for update of x
            """,ticket);
        if("APPROVED".equals(row.get("state"))) return new Result(ticket,"APPROVED");
        if(!"PROCESSING".equals(row.get("state"))) throw conflict();
        if(receipt==null) {
            db.update("update item_refunds set state='UNKNOWN' where ticket_id=?",ticket);
            return new Result(ticket,"UNKNOWN");
        }
        long goods=(Long)row.get("goods"),shipping=(Long)row.get("shipping");
        int bps=(Integer)row.get("fee_bps");
        int changed=db.update("""
            update order_items i set returned_at=now() from refund_lines l
            where l.ticket_id=? and i.id=l.item_id and i.order_id=? and i.returned_at is null
            """,ticket,order);
        if(changed!=db.queryForObject("select count(*) from refund_lines where ticket_id=?",Integer.class,ticket)) throw conflict();
        db.update("""
            update trades set excluded=true,exclusion_reason='RETURNED',excluded_at=now()
            where order_item_id in (select item_id from refund_lines where ticket_id=?) and not excluded
            """,ticket);
        db.update("""
            update listings l set status='HIDDEN',version=version+1,updated_at=now() from order_items i
            join refund_lines f on f.item_id=i.id where f.ticket_id=? and l.id=i.listing_id and l.status='SOLD'
            """,ticket);
        boolean full=(Long)row.get("remaining")==0;
        long retained=db.queryForObject("select coalesce(sum(unit_price),0) from order_items where order_id=? and returned_at is null",Long.class,order);
        long recovery=0;
        var payouts=db.queryForList("select * from settlements where order_id=? for update",order);
        if(!payouts.isEmpty()) {
            var payout=payouts.getFirst();
            long fee=SettlementService.fee(retained,bps);
            if("PAID".equals(payout.get("status"))) {
                recovery=goods+shipping-(SettlementService.fee(retained+goods,bps)-fee);
            } else {
                long rest=full?0:(Long)payout.get("shipping");
                MarketAudit.changed(db.update("""
                    update settlements set goods=?,shipping=?,fee=?,amount=?,status=?,updated_at=now()
                    where order_id=? and status='HELD' and claimed_by is null
                    """,retained,rest,fee,retained+rest-fee,full?"REVERSED":"HELD",order));
            }
        }
        db.update("""
            update item_refunds set state='APPROVED',transaction_key=?,completed_at=?,recovery_due=? where ticket_id=?
            """,receipt.transactionKey(),java.sql.Timestamp.from(receipt.completedAt()),recovery,ticket);
        MarketAudit.changed(db.update("""
            update orders set status=case when ? then 'REFUNDED' else status end,
                refund_actor=case when ? then 'ADMIN' else refund_actor end,dispute_open=false,updated_at=now(),version=version+1
            where id=? and dispute_open
            """,full,full,order));
        db.update("update support_tickets set status='RESOLVED',resolved_at=now() where id=?",ticket);
        db.update("update shipments set auto_confirm_notice_sent_at=null,version=version+1 where order_id=?",order);
        audit.record(actor,"ITEM_REFUND_APPROVED",ticket,receipt.transactionKey());
        for(String party:List.of("buyer_id","seller_id")) notifications.send(new NotificationCommand(
            (UUID)row.get(party),NotificationType.REFUND_RESULT,full?"전체 환불이 완료됐습니다.":"일부 상품이 환불됐습니다.",
            "주문 "+row.get("order_no")+" · "+(goods+shipping)+"원","ORDER",order,"item-refund:"+ticket+":"+party));
        return new Result(ticket,"APPROVED");
    }


    private record Probe(UUID actor, java.sql.Timestamp started, int attempt, PaymentGateway.ItemCancel command) {}

    // Lease one read at a time. The network call never holds a lock or posts a cancellation.
    boolean reconcileOne() {
        var probe=tx.execute(status -> db.query("""
            update item_refunds set lookup_count=lookup_count+1,
                next_lookup_at=now()+make_interval(mins=>least(60,2<<least(lookup_count,5)))
            where ticket_id=(select ticket_id from item_refunds
               where state in ('UNKNOWN','PROCESSING') and actor_id is not null
                 and started_at<now()-interval '2 minutes' and coalesce(next_lookup_at,started_at)<=now()
               order by coalesce(next_lookup_at,started_at),ticket_id limit 1 for update skip locked)
            returning actor_id,started_at,lookup_count,ticket_id
            """,(r,n)->new Probe(r.getObject(1,UUID.class),r.getTimestamp(2),r.getInt(3),
                    command(r.getObject(4,UUID.class)))).stream().findFirst().orElse(null));
        if (probe==null) return false;
        UUID ticket=UUID.fromString(probe.command().ticket());
        PaymentGateway.ItemReceipt receipt;
        try { receipt=gateway.lookupItemRefund(probe.command()); }
        catch (org.springframework.web.client.RestClientException unavailable) { receipt=null; }
        final var verified=receipt;
        tx.executeWithoutResult(status -> {
            lockOrder(ticket,probe.actor());
            if(db.update("""
                update item_refunds set state='PROCESSING' where ticket_id=? and actor_id=? and started_at=?
                  and lookup_count=? and state in ('UNKNOWN','PROCESSING')
                """,ticket,probe.actor(),probe.started(),probe.attempt())!=1) return;
            finish(probe.actor(),ticket,verified);
            if(verified!=null) audit.record(probe.actor(),"ITEM_REFUND_RECONCILED",ticket,"PG receipt verified by worker");
        });
        return true;
    }

    public int notifyAdmins() {
        var rows=db.queryForList("""
            select x.ticket_id,u.id admin_id,v.kind from item_refunds x cross join users u
            cross join lateral (values
                ('UNKNOWN',x.state='UNKNOWN' or (x.state='PROCESSING' and x.started_at<now()-interval '2 minutes')),
                ('SOON',x.refund_due_at>now() and x.refund_due_at<=now()+interval '24 hours'),
                ('OVERDUE',x.refund_due_at<=now())
            ) v(kind,send)
            where u.role='ADMIN' and u.status='ACTIVE' and x.state in ('REQUESTED','PROCESSING','UNKNOWN')
              and v.send and not exists (select from notifications n where n.dedupe_key=
                 'refund-alert:'||x.ticket_id||':'||v.kind||':'||u.id)
            order by x.refund_due_at,x.ticket_id limit 100
            """);
        for(var row:rows) {
            UUID ticket=(UUID)row.get("ticket_id"), admin=(UUID)row.get("admin_id");
            String kind=(String)row.get("kind");
            String title=switch(kind) {
                case "SOON" -> "환급 기한이 24시간 이내입니다.";
                case "OVERDUE" -> "환급 기한이 지났습니다.";
                default -> "부분 환불 결과를 확인해 주세요.";
            };
            notifications.send(new NotificationCommand(admin,NotificationType.RETURN_UPDATE,title,
                "운영 화면에서 해당 반품 건의 결제사 내역과 처리 상태를 확인하세요.","SUPPORT",ticket,
                "refund-alert:"+ticket+":"+kind+":"+admin));
        }
        return rows.size();
    }
    private static BusinessException conflict() {return new BusinessException(ErrorCode.CONFLICT);}
}
