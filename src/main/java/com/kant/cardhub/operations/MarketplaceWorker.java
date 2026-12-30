package com.kant.cardhub.operations;

import com.kant.cardhub.notification.application.NotificationCommand;
import com.kant.cardhub.notification.application.NotificationService;
import com.kant.cardhub.notification.domain.NotificationType;
import com.kant.cardhub.user.application.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="cardhub.worker.enabled", havingValue="true")
public class MarketplaceWorker {
    private final JdbcTemplate db;
    private final NotificationService notifications;
    private final UserService users;

    @Scheduled(fixedDelayString="PT1H")
    public void expireActivity() {
        db.update("delete from discovery_events where received_at<now()-interval '90 days'");
    }

    @Scheduled(fixedDelayString="PT15M")
    @Transactional
    public void notifyDeliveryDelay() {
        var admins=db.queryForList("select id from users where role='ADMIN' and status='ACTIVE'",UUID.class);
        if (admins.isEmpty()) return;
        var overdue=db.queryForList("""
            update shipments set delay_notified_at=now() where order_id in (
                select s.order_id from shipments s join delayed_shipments d on d.order_id=s.order_id
                where s.delay_notified_at is null order by s.created_at limit 100 for update of s skip locked
            ) returning order_id
            """,UUID.class);
        if (overdue.isEmpty()) return;
        for (UUID id:overdue) for (UUID actor:admins)
            notifications.send(new NotificationCommand(actor, NotificationType.DELIVERY_DELAY,
                    "발송 후 10일이 지났습니다.","배송 조회와 증빙 확인이 필요합니다.",
                    "ORDER",id,"delivery-delay:"+id+":"+actor));
    }

    @Scheduled(fixedDelayString="PT15M")
    @Transactional
    public void notifyDeadlines() {
        var reminders=db.queryForList("""
            select o.id,o.seller_id recipient,'ORDER' kind,o.order_no summary,o.ship_by deadline,'SHIP' state
            from orders o where o.status='PAID' and not o.dispute_open and o.ship_by between now() and now()+interval '6 hours'
            union all
            select f.id,case when f.status='PENDING' then f.seller_id else f.buyer_id end,
                'OFFER',left(coalesce(c.name_ko,v.source_name,c.name),100),f.expires_at,f.status
            from offers f join available_listings l on l.id=f.listing_id
            join card_variants v on v.id=l.card_variant_id join cards c on c.id=v.card_id
            where f.status in ('PENDING','COUNTERED','ACCEPTED') and f.expires_at between now() and now()+interval '3 hours'
            """);
        for(var r:reminders) {
            String state=r.get("state").toString();
            boolean order=state.equals("SHIP");
            String title=order?"발송 기한이 다가옵니다.":state.equals("ACCEPTED")?
                    "합의한 가격으로 주문할 기한이 다가옵니다.":"가격 제안에 답할 기한이 다가옵니다.";
            var at=((java.sql.Timestamp)r.get("deadline")).toInstant();
            var date=java.time.format.DateTimeFormatter.ofPattern("MM/dd HH:mm").withZone(java.time.ZoneId.of("Asia/Seoul")).format(at);
            notifications.send(new NotificationCommand((UUID)r.get("recipient"),
                    order?NotificationType.SHIPMENT_DUE:NotificationType.OFFER_REPLY,title,
                    r.get("summary")+" · "+date+"까지 (한국 시간)",r.get("kind").toString(),(UUID)r.get("id"),
                    "deadline:"+r.get("id")+":"+state+":"+at.getEpochSecond()));
        }
    }

    @Scheduled(fixedDelayString="PT15M")
    @Transactional
    public void notifyOverdue() {
        var rows = db.queryForList("""
            select id,seller_id,buyer_id from orders o where o.status='PAID' and ship_by<current_timestamp
                and not dispute_open and not exists(select 1 from notifications where dedupe_key='late:seller:'||o.id)
            order by ship_by limit 100 for update skip locked
            """);
        for (var row : rows) {
            UUID id = (UUID)row.get("id");
            notifications.send(new NotificationCommand((UUID)row.get("seller_id"),NotificationType.SHIPMENT_OVERDUE,
                    "발송 기한이 지났습니다.","발송 정보를 입력하거나 판매를 취소해 주세요.","ORDER",id,"late:seller:"+id));
            notifications.send(new NotificationCommand((UUID)row.get("buyer_id"),NotificationType.SHIPMENT_OVERDUE,
                    "주문 발송이 늦어지고 있습니다.","주문 내역에서 환불을 요청하거나 고객센터에 문의해 주세요.",
                    "ORDER",id,"late:buyer:"+id));
        }
    }

    @Scheduled(fixedDelayString="PT15M")
    @Transactional
    public void notifyLateReturns() {
        var late=db.queryForList("""
            select r.ticket_id,o.buyer_id,o.seller_id from order_returns r
            join orders o on r.order_id=o.id
            where r.status='APPROVED' and r.approved_at<=now()-interval '72 hours'
              and r.overdue_notified_at is null and o.dispute_open
            order by r.approved_at,r.ticket_id limit 100 for update of r skip locked
            """);
        for (var row:late) {
            var ticket=(UUID)row.get("ticket_id");
            for (String party:new String[]{"buyer_id","seller_id"}) {
                notifications.send(new NotificationCommand((UUID)row.get(party),NotificationType.RETURN_UPDATE,
                    "반송 운송장이 아직 등록되지 않았습니다.","고객센터에 반송 정보나 증빙을 남겨 주세요.",
                    "SUPPORT",ticket,"return-late:"+ticket+":"+party));
            }
            db.update("update order_returns set overdue_notified_at=now() where ticket_id=?",ticket);
        }
    }

    @org.springframework.beans.factory.annotation.Value("${cardhub.unfinished-signup-cleanup:false}")
    private boolean cleanupEnabled;

    @Scheduled(fixedDelayString="PT24H")
    @Transactional
    public void cleanupSignups() {
        if (!cleanupEnabled) return;
        var ids = db.queryForList("""
            select id from users u where role='USER' and status='ACTIVE' and birth_date is null and terms_agreed_at is null
            and updated_at < current_timestamp - interval '7 days'
            and not exists(select 1 from auth_sessions s where s.user_id=u.id and s.expires_at>current_timestamp and s.revoked_at is null)
            and not exists(select 1 from orders o where o.seller_id=u.id or o.buyer_id=u.id)
            and not exists(select 1 from listings l where l.seller_id=u.id)
            and not exists(select 1 from seller_profiles p where p.user_id=u.id)
            and not exists(select 1 from support_tickets t where t.user_id=u.id)
            order by updated_at limit 50 for update skip locked
            """,UUID.class);
        ids.forEach(users::withdraw);
    }
}
