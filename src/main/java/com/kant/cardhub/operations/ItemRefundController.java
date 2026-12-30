package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.payment.application.port.PaymentGateway;
import com.kant.cardhub.notification.application.*;
import com.kant.cardhub.notification.domain.NotificationType;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ItemRefundController {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final OrderRepository orders;
    private final SupportService support;
    private final NotificationService notifications;
    private final PaymentGateway gateway;
    private final MarketAudit audit;

    public record Request(@NotEmpty @Size(max=50) List<@NotNull UUID> itemIds,
                          @NotNull SupportService.Category category,@NotBlank @Size(max=500) String reason,UUID ticketId) {}
    public record Estimate(long goods,long shipping,long amount,long remaining,String returnPayer) {}
    public record Created(UUID ticketId,Estimate estimate) {}
    public record Result(UUID ticketId,String state) {}
    public record Recovery(@NotBlank @Size(max=120) String reference,@Positive long amount) {}

    private Estimate estimate(UUID buyer,UUID orderId,Request request) {
        var order=orders.findByIdForUpdate(orderId).orElseThrow(()->new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        order.requireBuyer(buyer);
        if(!Set.of("SHIPPED","DELIVERED","CONFIRMED").contains(order.getStatus().name())
                || !Set.of("WITHDRAWAL","WRONG_ITEM","DAMAGED","FAKE").contains(request.category().name())) throw conflict();
        var policy=db.queryForList("select * from business_orders where order_id=?",orderId);
        if(policy.isEmpty()) throw conflict();
        // Late claims remain available for an independent assessment, including delivery or disclosure errors.
        Set<UUID> ids=new HashSet<>(request.itemIds());
        if(ids.size()!=request.itemIds().size()) throw conflict();
        long goods=0,retained=0;
        for(var item:order.getItems()) {
            if(item.isReturned()) continue;
            if(ids.remove(item.getId())) goods+=item.getUnitPrice();
            else retained+=item.getUnitPrice();
        }
        if(!ids.isEmpty()||goods==0) throw conflict();
        long shipping=retained==0?order.getShippingFee():0;
        return new Estimate(goods,shipping,goods+shipping,retained+(retained==0?0:order.getShippingFee()),
                request.category()==SupportService.Category.WITHDRAWAL?"BUYER":"SELLER");
    }

    @PostMapping("/orders/{id}/returns/estimate")
    @Transactional
    public ApiResponse<Estimate> quote(@CurrentUserId UUID buyer,@PathVariable UUID id,@RequestBody @Valid Request input) {
        return ApiResponse.success(estimate(buyer,id,input));
    }

    @PostMapping("/orders/{id}/returns")
    @Transactional
    public ApiResponse<Created> request(@CurrentUserId UUID buyer,@PathVariable UUID id,@RequestBody @Valid Request input) {
        var quote=estimate(buyer,id,input);
        UUID ticket=input.ticketId();
        if(ticket==null) {
            ticket=support.create(buyer,new SupportService.Request(input.category(),id,null,null,input.reason()));
        } else if(!Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from support_tickets where id=? and user_id=? and order_id=?
                and category=? and dispute and status='OPEN')
                """,Boolean.class,ticket,buyer,id,input.category().name()))) throw conflict();
        db.update("insert into order_returns(ticket_id,order_id,status,reason) values(?,?,'REQUESTED',?)",ticket,id,input.reason());
        db.update("""
            insert into item_refunds(ticket_id,order_id,goods,shipping,amount,remaining,return_payer,state)
                values (?,?,?,?,?,?,?,'REQUESTED')
            """,ticket,id,quote.goods(),quote.shipping(),quote.amount(),quote.remaining(),quote.returnPayer());
        for(UUID item:input.itemIds()) MarketAudit.changed(db.update("""
            insert into refund_lines(ticket_id,item_id,unit_price)
            select ?,id,unit_price from order_items where id=? and order_id=? and returned_at is null
            """,ticket,item,id));
        return ApiResponse.success(new Created(ticket,quote));
    }

    @GetMapping("/orders/{id}/refunds")
    @Transactional(readOnly=true)
    public ApiResponse<List<Map<String,Object>>> list(@CurrentUserId UUID user,@PathVariable UUID id) {
        if(!Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from orders where id=? and ? in (buyer_id,seller_id))",
                Boolean.class,id,user))) throw new BusinessException(ErrorCode.FORBIDDEN);
        var history=db.queryForList("""
            select x.ticket_id as id,x.order_id,x.amount,x.shipping,x.remaining,x.return_payer,x.state as status,
              x.requested_at,x.approved_at as decided_at,x.completed_at,x.refund_due_at,
              (select array_agg(l.item_id order by l.item_id) from refund_lines l where l.ticket_id=x.ticket_id) item_ids
            from item_refunds x where order_id=?
            union all select id,order_id,amount,null,null,null,status,requested_at,decided_at,completed_at,null,null
             from refunds where order_id=? order by requested_at desc
            """,id,id);
        for(var row:history) {
            if(row.get("item_ids") instanceof java.sql.Array ids) {
                try { row.put("item_ids",Arrays.asList((Object[])ids.getArray())); }
                catch(java.sql.SQLException ex) {throw new IllegalStateException(ex);}
            } else row.put("item_ids",List.of());
        }
        return ApiResponse.success(history);
    }

    @GetMapping("/admin/returns/{ticket}")
    @Transactional(readOnly=true)
    public ApiResponse<Map<String,Object>> detail(@PathVariable UUID ticket) {
        var row=db.queryForList("""
            select x.ticket_id,x.order_id,x.goods,x.shipping,x.amount,x.remaining,x.return_payer,x.state,x.requested_at,
               x.received_at,x.refund_due_at,x.completed_at,x.recovery_due,x.recovered_at,t.category,r.status as return_status,
               b.withdraw_until,b.policy_version from item_refunds x join order_returns r using(ticket_id)
               join support_tickets t on t.id=x.ticket_id join business_orders b on b.order_id=x.order_id
            where x.ticket_id=?
            """,ticket).stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        row.put("items",db.queryForList("""
            select l.item_id,l.unit_price,i.listing_title from refund_lines l join order_items i on i.id=l.item_id
            where l.ticket_id=? order by l.item_id
            """,ticket));
        return ApiResponse.success(row);
    }

    @PostMapping("/admin/returns/{ticket}/refund")
    public ApiResponse<Result> refund(@CurrentUserId UUID actor,@PathVariable UUID ticket,
                                       @Valid @RequestBody OperationsController.Reason proof) {
        var command=tx.execute(status->prepare(actor,ticket,proof.reason()));
        if(command==null) return ApiResponse.success(new Result(ticket,"APPROVED"));
        PaymentGateway.ItemReceipt observed;
        try { observed=gateway.cancelItems(command); }
        catch(RuntimeException unavailable) { observed=null; }
        final var receipt=observed;
        return ApiResponse.success(tx.execute(status->finish(actor,ticket,receipt)));
    }

    private UUID lockOrder(UUID ticket,UUID actor) {
        return db.query("""
            select o.id from orders o join item_refunds x on x.order_id=o.id
            where x.ticket_id=? and ? not in(o.buyer_id,o.seller_id) for update of o
            """,(r,n)->r.getObject(1,UUID.class),ticket,actor).stream().findFirst()
            .orElseThrow(()->new BusinessException(ErrorCode.FORBIDDEN));
    }

    private PaymentGateway.ItemCancel prepare(UUID actor,UUID ticket,String reason) {
        UUID order=lockOrder(ticket,actor);
        if("APPROVED".equals(db.queryForObject("select state from item_refunds where ticket_id=?",String.class,ticket))) return null;
        if(Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from settlements where order_id=? and claimed_by is not null)
                or exists(select 1 from refunds where order_id=? and status<>'FAILED')
            """,Boolean.class,order,order))) throw conflict();
        MarketAudit.changed(db.update("""
            update item_refunds x set state='PROCESSING',started_at=now(),actor_id=?
            from order_returns r join orders o on o.id=r.order_id
            where r.ticket_id=x.ticket_id and r.status='RECEIVED' and o.dispute_open and x.ticket_id=?
              and (x.state in ('REQUESTED','UNKNOWN') or (x.state='PROCESSING' and x.started_at<now()-interval '2 minutes'))
              and x.amount+x.remaining=o.total_amount-(select coalesce(sum(amount),0) from item_refunds y
                  where y.order_id=o.id and y.state='APPROVED')
            """,actor,ticket));
        audit.record(actor,"ITEM_REFUND_REQUEST",ticket,reason);
        return db.queryForObject("""
            select p.payment_key,p.toss_order_id,p.amount,x.amount,x.remaining from item_refunds x
            join payments p on p.order_id=x.order_id join orders o on o.id=p.order_id
            where x.ticket_id=? and p.status='APPROVED' and p.amount=o.total_amount and p.toss_order_id=o.order_no
            """,(r,n)->new PaymentGateway.ItemCancel(r.getString(1),r.getString(2),r.getLong(3),
                r.getLong(4),r.getLong(5),ticket.toString()),ticket);
    }

    private Result finish(UUID actor,UUID ticket,PaymentGateway.ItemReceipt receipt) {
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

    @PostMapping("/admin/returns/{ticket}/recover")
    @Transactional
    public ApiResponse<Void> recover(@CurrentUserId UUID actor,@PathVariable UUID ticket,@Valid @RequestBody Recovery input) {
        lockOrder(ticket,actor);
        MarketAudit.changed(db.update("""
            update item_refunds set recovery_ref=?,recovered_at=now() where ticket_id=? and state='APPROVED'
               and recovery_due=? and recovered_at is null
            """,input.reference(),ticket,input.amount()));
        audit.record(actor,"ITEM_RECOVERY",ticket,input.reference());
        return ApiResponse.empty();
    }

    private static BusinessException conflict() {return new BusinessException(ErrorCode.CONFLICT);}
}
