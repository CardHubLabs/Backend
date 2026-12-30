package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.payment.application.port.PaymentGateway;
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
    private final ItemRefundService refunds;
    private final PaymentGateway gateway;
    private final MarketAudit audit;
    private final ReviewMode mode;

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
              x.requested_at,coalesce(x.approved_at,case when r.status='REJECTED' then r.updated_at end) as decided_at,x.completed_at,x.refund_due_at,
              (select array_agg(l.item_id order by l.item_id) from refund_lines l where l.ticket_id=x.ticket_id) item_ids
            from item_refunds x join order_returns r on r.ticket_id=x.ticket_id where x.order_id=?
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
        var command=tx.execute(status->refunds.prepare(actor,ticket,proof.reason()));
        if(command==null) return ApiResponse.success(new Result(ticket,"APPROVED"));
        PaymentGateway.ItemReceipt observed;
        try { observed=gateway.cancelItems(command); }
        catch(RuntimeException unavailable) { observed=null; }
        final var receipt=observed;
        return ApiResponse.success(tx.execute(status->refunds.finish(actor,ticket,receipt)));
    }

    @PostMapping("/admin/returns/{ticket}/recover")
    @Transactional
    public ApiResponse<Void> recover(@CurrentUserId UUID actor,@PathVariable UUID ticket,@Valid @RequestBody Recovery input) {
        if (!mode.allowTransfers()) throw new BusinessException(ErrorCode.CONFLICT,"이 환경에서는 이체 회수 기록이 차단되어 있습니다.");
        refunds.lockOrder(ticket,actor);
        MarketAudit.changed(db.update("""
            update item_refunds set recovery_ref=?,recovered_at=now() where ticket_id=? and state='APPROVED'
               and recovery_due=? and recovered_at is null
            """,input.reference(),ticket,input.amount()));
        audit.record(actor,"ITEM_RECOVERY",ticket,input.reference());
        return ApiResponse.empty();
    }

    private static BusinessException conflict() {return new BusinessException(ErrorCode.CONFLICT);}
}
