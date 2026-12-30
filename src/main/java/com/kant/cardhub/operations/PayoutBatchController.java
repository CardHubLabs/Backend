package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.common.security.CurrentUserId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.*;

/** The bank transfer occurs outside this service. Claims never time out automatically. */
@RestController
@RequestMapping("/api/v1/admin/settlement-batches")
@RequiredArgsConstructor
public class PayoutBatchController {
    private final SettlementService settlements;
    private final JdbcTemplate db;
    private final MarketAudit audit;

    public record Request(@NotNull UUID requestId,@NotNull UUID accountId,
                          @NotEmpty @Size(max=100) List<@NotNull UUID> settlementIds) {}
    public record Batch(UUID id,UUID accountId,UUID actor,long amount,String status,String reference,List<UUID> settlements) {}

    private Batch load(UUID id,boolean lock) {
        return db.query("select * from payout_batches where id=?"+(lock?" for update":""),(rs,n)->
            new Batch(id,rs.getObject("account_id",UUID.class),rs.getObject("claimed_by",UUID.class),
                rs.getLong("amount"),rs.getString("status"),rs.getString("reference"),
                db.queryForList("select settlement_id from payout_allocations where batch_id=? order by settlement_id",UUID.class,id)),
            id).stream().findFirst().orElse(null);
    }

    @GetMapping("/{id}")
    public ApiResponse<Batch> get(@PathVariable UUID id) {
        var batch=load(id,false);
        if(batch==null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        return ApiResponse.success(batch);
    }

    @PostMapping
    @Transactional
    public ApiResponse<Batch> claim(@CurrentUserId UUID actor,@Valid @RequestBody Request req) {
        var ids=req.settlementIds().stream().distinct().sorted(Comparator.comparing(UUID::toString)).toList();
        if(ids.size()!=req.settlementIds().size()) throw conflict();
        Batch prior=load(req.requestId(),true);
        if(prior!=null) {
            if(!prior.actor().equals(actor)||!prior.accountId().equals(req.accountId())||!ids.equals(prior.settlements())) throw conflict();
            return ApiResponse.success(prior);
        }
        var entries=db.queryForList("""
            select id,order_id,seller_id,amount from settlements
            where id=any(string_to_array(?,',')::uuid[]) and account_id=? order by order_id
            """,String.join(",",ids.stream().map(UUID::toString).toList()),req.accountId());
        if(entries.size()!=ids.size()) throw conflict();
        long total=0;
        for(var row:entries) {
            UUID id=(UUID)row.get("id");
            settlements.change(actor,id,SettlementService.Action.CLAIM,null,null);
            if(!Boolean.TRUE.equals(db.queryForObject("select account_id=? and amount=? from settlements where id=?",
                    Boolean.class,req.accountId(),row.get("amount"),id))) throw conflict();
            total=Math.addExact(total,(Long)row.get("amount"));
        }
        db.update("""
            insert into payout_batches(id,account_id,seller_id,claimed_by,amount,status) values(?,?,?,?,?,'CLAIMED')
            """,req.requestId(),req.accountId(),entries.getFirst().get("seller_id"),actor,total);
        for(var row:entries) db.update("insert into payout_allocations(batch_id,settlement_id,amount) values(?,?,?)",
                req.requestId(),row.get("id"),row.get("amount"));
        audit.record(actor,"BATCH_CLAIM",req.requestId(),"count="+ids.size());
        return get(req.requestId());
    }

    @PostMapping("/{id}/pay")
    @Transactional
    public ApiResponse<Batch> pay(@CurrentUserId UUID actor,@PathVariable UUID id,
                                  @Valid @RequestBody SettlementService.Receipt receipt) {
        return finish(actor,id,receipt,null,false);
    }

    @PostMapping("/{id}/record-transfer")
    @Transactional
    public ApiResponse<Batch> recordTransfer(@CurrentUserId UUID actor,@PathVariable UUID id,
                    @Valid @RequestBody SettlementService.Receipt receipt) {
        return finish(actor,id,receipt,null,true);
    }

    @PostMapping("/{id}/cancel")
    @Transactional
    public ApiResponse<Batch> cancel(@CurrentUserId UUID actor,@PathVariable UUID id,
                                     @Valid @RequestBody OperationsController.Reason input) {
        return finish(actor,id,null,input.reason(),false);
    }

    private ApiResponse<Batch> finish(UUID actor,UUID id,SettlementService.Receipt receipt,String reason,boolean alreadyTransferred) {
        var batch=load(id,true);
        if(batch==null || !actor.equals(batch.actor())) throw conflict();
        boolean paid=receipt!=null;
        if(paid && (!batch.accountId().equals(receipt.accountId()) || batch.amount()!=receipt.amount()
                || receipt.reference().startsWith("allocation:"))) throw conflict();
        if(!"CLAIMED".equals(batch.status())) {
            if(paid && receipt.reference().equals(batch.reference())) return ApiResponse.success(batch);
            throw conflict();
        }
        if(paid) db.update("insert into transfer_receipts values(?,?)",receipt.reference(),id);
        for(var row:db.queryForList("""
                select a.settlement_id,a.amount,s.status from payout_allocations a join settlements s on s.id=a.settlement_id
                where a.batch_id=? and a.active order by s.order_id
                """,id)) {
            UUID settlement=(UUID)row.get("settlement_id");
            var action=!paid?SettlementService.Action.CANCEL_CLAIM:
                    alreadyTransferred && "HELD".equals(row.get("status"))?SettlementService.Action.RECORD_TRANSFER:SettlementService.Action.PAY;
            var line=paid?new SettlementService.Receipt("allocation:"+id+":"+settlement,(Long)row.get("amount"),batch.accountId()):null;
            settlements.change(actor,settlement,action,line,reason,id);
        }
        db.update("update payout_allocations set active=false where batch_id=?",id);
        db.update("update payout_batches set status=?,reference=?,closed_at=now() where id=?",
                paid?"PAID":"CANCELLED",paid?receipt.reference():null,id);
        audit.record(actor,paid?"BATCH_PAY":"BATCH_CANCEL",id,paid?receipt.reference():reason);
        return get(id);
    }

    private static BusinessException conflict(){return new BusinessException(ErrorCode.CONFLICT);}
}
