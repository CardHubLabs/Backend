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

    public record Receipt(@NotBlank @Pattern(regexp="[a-zA-Z0-9._:/-]{4,120}") String reference,
                          @Positive long amount, @NotNull UUID accountId) {}
    public enum Action { HOLD, RELEASE, PAY, RECOVER }
    private record Entry(UUID id, UUID order, UUID seller, UUID account, String state, long amount, String receipt) {}
    public static long fee(long goods, int bps) {
        return BigDecimal.valueOf(goods).multiply(BigDecimal.valueOf(bps,4))
                .setScale(0,RoundingMode.HALF_UP).longValueExact();
    }

    @Transactional
    public void schedule(Order order) {
        audit.requireClear(order.getId());
        var seller = sellers.profile(order.getSellerId());
        long fee = fee(order.getItemSubtotal(),order.getFeeBps());
        long net = order.getTotalAmount()-fee;
        UUID id = UUID.randomUUID();
        String state = seller.ready() ? "SCHEDULED" : "HELD";
        db.update("""
            insert into settlements(id,order_id,seller_id,account_id,goods,shipping,fee,amount,status,created_at,updated_at)
            values(?,?,?,?,?,?,?,?,?,current_timestamp,current_timestamp)
            """,id,order.getId(),order.getSellerId(),seller.ready()?seller.accountId():null,
                order.getItemSubtotal(),order.getShippingFee(),fee,net,state);
        history(id,null,state,net,null,null);
        notifications.send(new NotificationCommand(order.getSellerId(), NotificationType.SETTLEMENT,
                "정산 내역이 등록됐습니다.", "판매자 정보에서 지급 상태를 확인해 주세요.",
                "ORDER", order.getId(), "settlement-created:" + order.getId()));
    }

    public List<Map<String,Object>> list(UUID seller, int page) {
        return db.queryForList("""
            select s.id,s.order_id,s.seller_id,s.account_id,s.goods,s.shipping,s.fee,s.amount,s.status,
                   s.paid_at,s.created_at,o.order_no,a.bank,a.last_four from settlements s join orders o on o.id=s.order_id
            left join payout_accounts a on a.id=s.account_id
            where (?::uuid is null or s.seller_id=?) order by s.created_at desc,s.id limit 50 offset ?
            """,seller,seller,MarketAudit.offset(page));
    }

    public List<Map<String,Object>> history(UUID id) {
        return db.queryForList("select * from settlement_transactions where settlement_id=? order by created_at,id",id);
    }

    // Always lock the order before its settlement. Refunds, disputes and receipts share the same ordering.
    @Transactional
    public void change(UUID actor, UUID id, Action action, Receipt receipt, String reason) {
        var orders = db.queryForList("select order_id from settlements where id=?",UUID.class,id);
        if (orders.isEmpty()) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        UUID orderId = orders.getFirst();
        String status = db.queryForObject("select status from orders where id=? for update",String.class,orderId);
        Entry s = lock(orderId).orElseThrow();
        if (actor.equals(s.seller())) throw new BusinessException(ErrorCode.FORBIDDEN);
        if (action == Action.PAY || action == Action.RECOVER) {
            if (receipt==null || receipt.amount()!=s.amount() || !receipt.accountId().equals(s.account())) throw conflict();
            if (action==Action.PAY && s.state().equals("PAID") && receipt.reference().equals(s.receipt())) return;
        }
        if (action != Action.HOLD && action != Action.RECOVER) {
            audit.requireClear(orderId);
            if (!"CONFIRMED".equals(status)) throw conflict();
            sellers.requireReady(s.seller());
        }
        String ref = receipt == null ? null : receipt.reference();
        switch (action) {
            case HOLD -> {
                if (!s.state().equals("SCHEDULED")) throw conflict();
                update(id,"HELD");
            }
            case RELEASE -> {
                if (!s.state().equals("HELD")) throw conflict();
                db.update("update settlements set account_id=? where id=?",sellers.profile(s.seller()).accountId(),id);
                update(id,"SCHEDULED");
            }
            case PAY -> {
                if (!s.state().equals("SCHEDULED") || !s.account().equals(sellers.profile(s.seller()).accountId()))
                    throw conflict();
                // This records an externally confirmed receipt. No funds are transferred by this endpoint.
                db.update("update settlements set paid_at=current_timestamp,payout_ref=? where id=?",ref,id);
                update(id,"PAID");
            }
            case RECOVER -> {
                if (!s.state().equals("RECOVERY_REQUIRED") || !"REFUNDED".equals(status)) throw conflict();
                update(id,"RECOVERED");
            }
        }
        history(id,actor,action.name(),s.amount(),ref,reason);
        audit.record(actor,"SETTLEMENT_"+action,id,reason==null?ref:reason);
        notice(s);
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
            rs.getString("status"),rs.getLong("amount"),rs.getString("payout_ref")),order).stream().findFirst();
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
        notifications.send(new NotificationCommand(s.seller(),NotificationType.SETTLEMENT,"정산 상태가 변경됐습니다.",
                "판매 내역에서 확인해 주세요.","ORDER",s.order(),"settlement:"+UUID.randomUUID()));
    }

    private BusinessException conflict() {
        return new BusinessException(ErrorCode.CONFLICT,"정산 상태, 등록 계좌와 금액을 다시 확인해 주세요.");
    }
}
