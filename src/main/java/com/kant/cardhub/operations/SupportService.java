package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.notification.application.NotificationCommand;
import com.kant.cardhub.notification.application.NotificationService;
import com.kant.cardhub.notification.domain.NotificationType;
import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import com.kant.cardhub.user.application.ActiveUserLock;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class SupportService {
    private final JdbcTemplate db;
    private final OrderRepository orders;
    private final MarketAudit audit;
    private final SettlementService settlements;
    private final NotificationService notifications;
    private final ActiveUserLock users;

    public enum Category { FAKE, WRONG_ITEM, DAMAGED, NOT_SHIPPED, NOT_RECEIVED, LISTING, USER, OTHER, WITHDRAWAL }
    public record Request(@NotNull Category category, UUID orderId, UUID listingId, UUID reportedUserId,
                          @NotBlank @Size(max=2000) String body) {}

    private Order lock(UUID id) {
        return orders.findByIdForUpdate(id).orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
    }

    @Transactional
    public UUID create(UUID user, Request req) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from users where id=? and status='SUSPENDED')
            """,Boolean.class,user)) || req.category()==Category.USER || req.category()==Category.LISTING)
            users.requireActive(user);
        boolean dispute = switch (req.category()) {
            case USER, LISTING, OTHER -> false;
            default -> true;
        };
        if ((req.category()==Category.LISTING) != (req.listingId()!=null)
                || (req.category()==Category.USER) != (req.reportedUserId()!=null)
                || dispute != (req.orderId()!=null) || user.equals(req.reportedUserId()))
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "문의 대상과 유형을 확인해 주세요.");
        if (req.listingId()!=null && !Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from listings where id=? and seller_id<>? and status not in ('DELETED','HIDDEN'))
                """,Boolean.class,req.listingId(),user))) throw new BusinessException(ErrorCode.LISTING_NOT_FOUND);
        if (req.reportedUserId()!=null && !Boolean.TRUE.equals(db.queryForObject(
                "select exists(select 1 from users where id=? and status='ACTIVE')",Boolean.class,req.reportedUserId())))
            throw new BusinessException(ErrorCode.USER_NOT_FOUND);
        Order order=null;
        if (dispute) {
            order = lock(req.orderId());
            order.openDispute(user);
            settlements.freeze(req.orderId(),req.category().name());
        }
        UUID id = UUID.randomUUID();
        db.update("""
            insert into support_tickets(id,user_id,order_id,listing_id,reported_user_id,category,body,status,dispute,created_at)
            values(?,?,?,?,?,?,?,'OPEN',?,current_timestamp)
            """,id,user,req.orderId(),req.listingId(),req.reportedUserId(),req.category().name(),req.body().trim(),dispute);
        if (dispute) notifications.send(new NotificationCommand(order.getSellerId(),
                NotificationType.DISPUTE_UPDATE,"거래 분쟁이 접수되었습니다.",
                order.getOrderNo()+("PAID".equals(order.getStatus().name())
                    ? " · 확인이 끝날 때까지 발송하지 마세요." : " · 고객센터에서 확인해 주세요."),
                "SUPPORT",id,"open:"+id));
        return id;
    }

    public List<Map<String,Object>> list(UUID owner, int page) {
        return db.queryForList("""
            select t.* from support_activity t left join orders o on o.id=t.order_id
            where (?::uuid is null or t.user_id=? or o.seller_id=?)
            order by t.status,(last_author_role='ADMIN'),last_message_at desc,t.id limit 50 offset ?
            """,owner,owner,owner,MarketAudit.offset(page));
    }

    @Transactional
    public void resolve(UUID actor, UUID id, String reply) {
        var rows = db.queryForList("select user_id,order_id,reported_user_id from support_tickets where id=?",id);
        if (rows.isEmpty()) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        var row = rows.getFirst();
        UUID owner = (UUID)row.get("user_id");
        UUID orderId = (UUID)row.get("order_id");
        if (actor.equals(owner) || actor.equals(row.get("reported_user_id"))) throw new BusinessException(ErrorCode.FORBIDDEN);
        if (orderId!=null) {
            Order order = lock(orderId);
            if (actor.equals(order.getSellerId())) throw new BusinessException(ErrorCode.FORBIDDEN);
            db.queryForObject("select id from support_tickets where id=? for update",UUID.class,id);
            if (Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from order_returns where ticket_id=? and
                    (status in ('REQUESTED','APPROVED','SHIPPED','DISPUTED') or (status='RECEIVED' and ? <> 'REFUNDED'
                      and not exists(select 1 from item_refunds x where x.ticket_id=order_returns.ticket_id and x.state='APPROVED'))))
                """,Boolean.class,id,order.getStatus().name())))
                throw new BusinessException(ErrorCode.CONFLICT,"반품과 환불 처리를 먼저 완료해 주세요.");
            order.closeDispute();
            db.update("""
                update shipments set auto_confirm_notice_sent_at=null,version=version+1,updated_at=now()
                where order_id=? and status='DELIVERED' and auto_confirm_notice_sent_at is not null
                """,orderId);
            notifications.send(new NotificationCommand(order.getSellerId(),NotificationType.DISPUTE_UPDATE,
                    "거래 분쟁이 종결되었습니다.","고객센터에서 확인해 주세요.","SUPPORT",id,"resolved:"+id));
            // A held payout requires a separate, audited release even after the reply.
        }
        MarketAudit.changed(db.update("""
            update support_tickets set status='RESOLVED',resolved_at=current_timestamp where id=? and status='OPEN'
            """,id));
        db.update("""
            insert into support_replies(id,ticket_id,actor_id,body,created_at) values(?,?,?,?,current_timestamp)
            """,UUID.randomUUID(),id,actor,reply);
        audit.record(actor,"SUPPORT_RESOLVE",id,null);
        notifications.send(new NotificationCommand(owner,NotificationType.SUPPORT_REPLY,"문의에 답변이 도착했습니다.",
                "고객센터에서 확인해 주세요.","SUPPORT",id,"support:"+id));
    }
}
