package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.notification.application.NotificationCommand;
import com.kant.cardhub.notification.application.NotificationService;
import com.kant.cardhub.notification.domain.NotificationType;
import com.kant.cardhub.order.domain.Order;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

@Service
@RequiredArgsConstructor
public class SettlementService {
    private final JdbcTemplate db;
    private final SellerService sellers;
    private final MarketAudit audit;
    private final NotificationService notifications;
    private final com.kant.cardhub.payment.infrastructure.TossPaymentProperties payments;

    public record Receipt(@NotBlank @Pattern(regexp="[a-zA-Z0-9._:/-]{4,120}") String reference,
                          @Positive long amount, @NotNull UUID accountId) {}
    public enum Action { CLAIM, CANCEL_CLAIM, RECORD_TRANSFER, HOLD, RELEASE, PAY, RECOVER }
    private record Entry(UUID id, UUID order, UUID seller, UUID account, String state, long amount, String receipt, UUID claimant) {}
    public static long fee(long goods, int bps) {
        return BigDecimal.valueOf(goods).multiply(BigDecimal.valueOf(bps,4))
                .setScale(0,RoundingMode.HALF_UP).longValueExact();
    }

    @Transactional
    public void schedule(Order order) {
        audit.requireClear(order.getId());
        var seller = sellers.profile(order.getSellerId());
        long retained=order.getItems().stream().filter(i->!i.isReturned()).mapToLong(i->i.getUnitPrice()).sum();
        long fee = fee(retained,order.getFeeBps());
        long net = retained+order.getShippingFee()-fee;
        UUID id = UUID.randomUUID();
        boolean reviewed=Boolean.TRUE.equals(db.queryForObject(
                """
                select exists(select 1 from support_tickets where order_id=? and dispute)
                    or exists(select 1 from order_risk_reviews where order_id=? and resolved_at is null)
                """,Boolean.class,order.getId(),order.getId()));
        String state = seller.ready() && !reviewed ? "SCHEDULED" : "HELD";
        db.update("""
            insert into settlements(id,order_id,seller_id,account_id,goods,shipping,fee,amount,status,created_at,updated_at)
            values(?,?,?,?,?,?,?,?,?,current_timestamp,current_timestamp)
            """,id,order.getId(),order.getSellerId(),seller.ready()?seller.accountId():null,
                retained,order.getShippingFee(),fee,net,state);
        history(id,null,state,net,null,reviewed?"DISPUTE_REVIEW":null);
        notifications.send(new NotificationCommand(order.getSellerId(), NotificationType.SETTLEMENT,
                "정산 내역이 등록됐습니다.", "판매자 정보에서 지급 상태를 확인해 주세요.",
                "ORDER", order.getId(), "settlement-created:" + order.getId()));
    }

    public List<Map<String,Object>> list(UUID seller, int page) {
        return list(seller,page,List.of(),false);
    }
    public List<Map<String,Object>> list(UUID seller,int page,List<String> states,boolean oldest) {
        return db.queryForList("""
            select s.id,s.order_id,s.seller_id,s.account_id,s.goods,s.shipping,s.fee,s.amount,s.status,
                   case when ?::uuid is null then s.claimed_by end as claimed_by,s.claimed_at,
                   s.paid_at,s.created_at,o.order_no,a.bank,a.last_four,b.withdraw_until,
                   case when ?::uuid is null and w.reviewed_at is null then w.reasons end as watch_reasons,
                   (select coalesce(sum(recovery_due),0) from item_refunds
                       where order_id=s.order_id and recovered_at is null) as item_recovery_due
            from settlements s join orders o on o.id=s.order_id
            left join payout_accounts a on a.id=s.account_id
            left join trade_watch w on w.order_id=o.id left join business_orders b on b.order_id=o.id
            where (?::uuid is null or s.seller_id=?) and (?='' or s.status=any(string_to_array(?,',')))
            order by case when ? then s.created_at end asc,s.created_at desc,s.id limit 50 offset ?
            """,seller,seller,seller,seller,String.join(",",states),String.join(",",states),oldest,MarketAudit.offset(page));
    }

    public List<Map<String,Object>> history(UUID id) {
        return db.queryForList("select * from settlement_transactions where settlement_id=? order by created_at,id",id);
    }

    // Always lock the order before its settlement. Refunds, disputes and receipts share the same ordering.
    @Transactional
    public void change(UUID actor, UUID id, Action action, Receipt receipt, String reason) {
        change(actor,id,action,receipt,reason,null);
    }

    void change(UUID actor,UUID id,Action action,Receipt receipt,String reason,UUID batch) {
        var orders = db.queryForList("select order_id from settlements where id=?",UUID.class,id);
        if (orders.isEmpty()) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        UUID orderId = orders.getFirst();
        String status = db.queryForObject("select status from orders where id=? for update",String.class,orderId);
        Entry s = lock(orderId).orElseThrow();
        if (actor.equals(s.seller()) || Boolean.TRUE.equals(db.queryForObject("select buyer_id=? from orders where id=?",Boolean.class,actor,orderId)))
            throw new BusinessException(ErrorCode.FORBIDDEN);
        if (batch==null && action!=Action.HOLD && action!=Action.RECOVER && Boolean.TRUE.equals(db.queryForObject(
            "select exists(select 1 from payout_allocations where settlement_id=? and active)",Boolean.class,id))) throw conflict();
        boolean paid = action == Action.PAY || action == Action.RECORD_TRANSFER;
        if (paid || action == Action.RECOVER) {
            if (receipt==null || batch==null && receipt.reference().startsWith("allocation:") || receipt.amount()!=s.amount() || !receipt.accountId().equals(s.account())) throw conflict();
            if (paid && s.state().equals("PAID") && receipt.reference().equals(s.receipt())) return;
        }
        if (action == Action.CLAIM || action == Action.RELEASE || action == Action.PAY) {
            audit.requireClear(orderId);
            if (Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from order_risk_reviews where order_id=? and resolved_at is null)
                    or exists(select 1 from order_items i join listings l on i.listing_id=l.id
                              where i.order_id=? and l.moderation_status='BLOCKED')
                """,Boolean.class,orderId,orderId))) throw conflict();
            if ("toss".equals(payments.provider())) requireSynced(orderId);
            if (Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from provider_differences where order_id=?)",
                    Boolean.class,orderId))) throw new BusinessException(ErrorCode.CONFLICT,"PG 거래 내역과 일치하지 않아 정산할 수 없습니다.");
            if (!"CONFIRMED".equals(status)) throw conflict();
            if(Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from business_orders b join orders o on b.order_id=o.id
                    join seller_profiles p on p.user_id=o.seller_id where b.order_id=?
                    and (b.withdraw_until is null or b.withdraw_until>now() or p.seller_type<>'SOLE_TRADER'
                         or p.verified_at is null))
                """,Boolean.class,orderId))) throw new BusinessException(ErrorCode.CONFLICT,"사업자 심사와 청약철회 기간을 확인해 주세요.");
            if(!sellers.profile(s.seller()).ready()) {
                boolean verified=Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select 1 from settlements s join users u on u.id=s.seller_id
                     join seller_profiles p on p.user_id=u.id join payout_accounts a on a.seller_id=u.id
                     join order_risk_reviews r on r.order_id=s.order_id
                     where s.id=? and u.status='SUSPENDED' and p.verified_at is not null and a.verified_at is not null
                     and a.retired_at is null and r.resolved_at is not null and r.reviewed_by is not null
                     and (? or (s.release_verification_id=p.verification_id and s.account_id=a.id)))
                    """,Boolean.class,id,action==Action.RELEASE));
                if(!verified) throw conflict();
            }
        }
        String ref = receipt == null ? null : receipt.reference();
        switch (action) {
            case CLAIM -> {
                if (!s.state().equals("SCHEDULED") || s.claimant()!=null
                        || !sellers.profile(s.seller()).accountId().equals(s.account())) throw conflict();
                db.update("update settlements set claimed_by=?,claimed_at=now(),updated_at=now() where id=?",actor,id);
            }
            case CANCEL_CLAIM -> {
                // A human must confirm non-transfer with the bank. Claims never expire automatically.
                if (s.claimant()==null || reason==null || reason.isBlank()) throw conflict();
                db.update("update settlements set claimed_by=null,claimed_at=null,updated_at=now() where id=?",id);
                update(id,"HELD");
            }
            case RECORD_TRANSFER -> {
                // A dispute may have frozen the row while the bank was processing the transfer.
                if (!s.state().equals("HELD") || !actor.equals(s.claimant())) throw conflict();
                recordPayment(id,ref);
            }
            case HOLD -> {
                if (!s.state().equals("SCHEDULED")) throw conflict();
                update(id,"HELD");
            }
            case RELEASE -> {
                if (!s.state().equals("HELD") || s.claimant()!=null || reason==null || reason.isBlank()) throw conflict();
                var verified=sellers.profile(s.seller());
                db.update("update settlements set account_id=?,release_verification_id=? where id=?",verified.accountId(),verified.verificationId(),id);
                update(id,"SCHEDULED");
            }
            case PAY -> {
                if (!actor.equals(s.claimant()) || !s.state().equals("SCHEDULED") || !s.account().equals(sellers.profile(s.seller()).accountId()))
                    throw conflict();
                // This records an externally confirmed receipt. No funds are transferred by this endpoint.
                recordPayment(id,ref);
            }
            case RECOVER -> {
                if (!s.state().equals("RECOVERY_REQUIRED") || !"REFUNDED".equals(status)) throw conflict();
                update(id,"RECOVERED");
            }
        }
        history(id,actor,action.name(),s.amount(),ref,reason);
        audit.record(actor,"SETTLEMENT_"+action,id,reason==null?ref:reason);
        if (action!=Action.CLAIM) notice(s);
    }

    /** Keep the order lock before the settlement lock, including while a bank transfer is outstanding. */
    public void reviewRisk(UUID actor,UUID seller,UUID listing) {
        var affected=db.queryForList("""
            select o.id from orders o where o.seller_id=? and o.status not in ('REFUNDED','CANCELLED')
            and not exists(select 1 from settlements s where s.order_id=o.id and s.status in ('PAID','REVERSED','RECOVERY_REQUIRED','RECOVERED'))
            and (?::uuid is null or exists(select 1 from order_items i where i.order_id=o.id and i.listing_id=?))
            order by o.id for update
            """,UUID.class,seller,listing,listing);
        String cause=listing==null?"SELLER_SUSPENDED":"LISTING_BLOCKED";
        for (var id:affected) {
            if(listing==null && Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from order_risk_reviews where order_id=? and cause='SELLER_SUSPENDED' and resolved_at is not null)
                """,Boolean.class,id))) {
                freeze(id,cause);
                continue;
            }
            db.update("""
                insert into order_risk_reviews(order_id,cause,requested_by) values(?,?,?)
                on conflict(order_id) do update set cause=excluded.cause,requested_by=excluded.requested_by,
                  opened_at=now(),reviewed_by=null,resolved_at=null,decision=null
                """,id,cause,actor);
            freeze(id,cause);
        }
    }

    private void recordPayment(UUID id,String reference) {
        if(!reference.startsWith("allocation:")) db.update("insert into transfer_receipts(reference,transfer_id) values (?,?)",reference,id);
        db.update("update settlements set paid_at=now(),payout_ref=?,claimed_by=null,claimed_at=null where id=?",reference,id);
        update(id,"PAID");
    }

    void requireSynced(UUID orderId) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from payments p where p.order_id=? and p.status='APPROVED'
                and not exists(select 1 from pending_provider_checks c where c.order_id=p.order_id))
            """,Boolean.class,orderId)))
            throw new BusinessException(ErrorCode.CONFLICT,"결제일부터 어제까지 PG 대사를 완료한 후 정산해 주세요.");
    }

    public void requireRefundable(UUID orderId) {
        if(Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from item_refunds where order_id=? and state<>'CLOSED')
                or exists(select 1 from business_orders b join orders o on o.id=b.order_id
                    where b.order_id=? and o.status in ('SHIPPED','DELIVERED','CONFIRMED'))
            """,Boolean.class,orderId,orderId))) throw new BusinessException(ErrorCode.CONFLICT,"품목별 환불 내역에서 처리해 주세요.");
        if (lock(orderId).filter(s -> s.claimant()!=null).isPresent())
            throw new BusinessException(ErrorCode.CONFLICT,"송금 결과를 은행에서 확인한 뒤 지급 증빙 또는 미송금 확인을 등록해 주세요.");
        if (Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from order_returns where order_id=? and status in ('REQUESTED','APPROVED','SHIPPED','DISPUTED'))
            """,Boolean.class,orderId))) throw new BusinessException(ErrorCode.CONFLICT,"반품 절차가 진행 중입니다.");
    }

    @Transactional
    public void freeze(UUID orderId, String reason) {
        lock(orderId).filter(s -> s.state().equals("SCHEDULED")).ifPresent(s -> {
            update(s.id(),"HELD");
            history(s.id(),null,"HELD",s.amount(),null,reason);
            notice(s);
        });
    }

    @Transactional
    public void reverse(UUID orderId) {
        lock(orderId).ifPresent(s -> {
            String next = s.state().equals("PAID") ? "RECOVERY_REQUIRED" : "REVERSED";
            update(s.id(),next);
            history(s.id(),null,next,s.amount(),null,"REFUNDED");
            notice(s);
        });
    }

    private Optional<Entry> lock(UUID order) {
        return db.query("select * from settlements where order_id=? for update",(rs,n) -> new Entry(
            rs.getObject("id",UUID.class),order,rs.getObject("seller_id",UUID.class),rs.getObject("account_id",UUID.class),
            rs.getString("status"),rs.getLong("amount"),rs.getString("payout_ref"),rs.getObject("claimed_by",UUID.class)),order).stream().findFirst();
    }

    private void update(UUID id,String state) {
        MarketAudit.changed(db.update("update settlements set status=?,updated_at=current_timestamp where id=?",state,id));
    }

    private void history(UUID id, UUID actor, String action, long amount, String ref, String reason) {
        db.update("""
            insert into settlement_transactions(id,settlement_id,actor_id,action,amount,reference,reason,created_at)
            values(?,?,?,?,?,?,?,current_timestamp)
            """,UUID.randomUUID(),id,actor,action,amount,ref,reason);
    }

    private void notice(Entry s) {
        String state=db.queryForObject("select status from settlements where id=?",String.class,s.id());
        String title=switch(state) {
            case "HELD" -> "정산 지급을 보류했습니다.";
            case "SCHEDULED" -> "정산 보류가 해제됐습니다.";
            case "PAID" -> "정산금 지급이 완료됐습니다.";
            case "RECOVERY_REQUIRED" -> "환불로 정산금 회수가 필요합니다.";
            case "RECOVERED" -> "정산금 회수가 완료됐습니다.";
            default -> "환불로 지급이 취소됐습니다.";
        };
        notifications.send(new NotificationCommand(s.seller(),NotificationType.SETTLEMENT,title,
                "주문 "+db.queryForObject("select order_no from orders where id=?",String.class,s.order())+" · "+s.amount()+"원","ORDER",s.order(),"settlement:"+UUID.randomUUID()));
    }

    private BusinessException conflict() {
        return new BusinessException(ErrorCode.CONFLICT,"정산 상태, 등록 계좌와 금액을 다시 확인해 주세요.");
    }
}
