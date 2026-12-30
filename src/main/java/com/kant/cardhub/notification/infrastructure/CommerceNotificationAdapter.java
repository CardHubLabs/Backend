package com.kant.cardhub.notification.infrastructure;

import com.kant.cardhub.notification.application.NotificationCommand;
import com.kant.cardhub.notification.application.NotificationService;
import com.kant.cardhub.notification.domain.NotificationType;
import com.kant.cardhub.order.application.port.CommerceEvent;
import com.kant.cardhub.order.application.port.CommerceEventPort;
import org.springframework.stereotype.Component;

@Component
public class CommerceNotificationAdapter implements CommerceEventPort {

    private final NotificationService notificationService;

    private final org.springframework.jdbc.core.JdbcTemplate db;

    public CommerceNotificationAdapter(NotificationService notificationService,org.springframework.jdbc.core.JdbcTemplate db) {
        this.db=db;
        this.notificationService = notificationService;
    }

    @Override
    public void publish(CommerceEvent event) {
        NotificationType type = NotificationType.valueOf(event.type().name());
        notificationService.send(new NotificationCommand(
                event.recipientId(),
                type,
                title(type),
                orderSummary(event)+" · "+message(type)+(type==NotificationType.AUTO_CONFIRM_NOTICE?deadline(event):""),
                "ORDER",
                event.orderId(),
                event.dedupeKey()
        ));
    }

    private String deadline(CommerceEvent event) {
        return db.query("""
            select to_char(greatest(delivered_at+interval '7 days',coalesce(auto_confirm_notice_sent_at,now())
                +interval '1 day') at time zone 'Asia/Seoul','YYYY-MM-DD HH24:MI') from shipments where order_id=?
            """,(r,n)->" 예정 시각 "+r.getString(1)+" (한국 시간)",event.orderId()).stream().findFirst().orElse("");
    }

    private String orderSummary(CommerceEvent event) {
        return db.query("""
            select left(min(i.listing_title),100),count(*),o.total_amount,o.order_no from orders o
            join order_items i on i.order_id=o.id where o.id=? group by o.id
            """,(r,n)->r.getString(4)+" · "+r.getString(1)+(r.getInt(2)>1?" 외 "+(r.getInt(2)-1)+"장":"")
                +String.format(java.util.Locale.KOREA," · %,d원",r.getLong(3)),event.orderId())
                .stream().findFirst().orElse("주문 내역");
    }

    private String title(NotificationType type) {
        return switch (type) {
            case PAYMENT_DONE -> "결제가 완료됐어요";
            case SALE_MADE -> "판매가 성사됐어요";
            case SHIPPED -> "상품이 발송됐어요";
            case CONFIRMED -> "구매가 확정됐어요";
            case AUTO_CONFIRM_NOTICE -> "곧 구매가 자동 확정돼요";
            default -> throw new IllegalArgumentException("Unsupported commerce notification: " + type);
        };
    }

    private String message(NotificationType type) {
        return switch (type) {
            case PAYMENT_DONE -> "주문 결제가 정상적으로 완료되었습니다.";
            case SALE_MADE -> "등록한 상품의 주문이 결제되었습니다.";
            case SHIPPED -> "판매자가 운송장 정보를 등록했습니다.";
            case CONFIRMED -> "거래가 구매 확정 상태로 변경되었습니다.";
            case AUTO_CONFIRM_NOTICE -> "이 안내 후 최소 24시간이 지나면 구매가 자동 확정됩니다. 문제가 있으면 주문 상세에서 거래 분쟁을 접수해 주세요.";
            default -> throw new IllegalArgumentException("Unsupported commerce notification: " + type);
        };
    }
}

