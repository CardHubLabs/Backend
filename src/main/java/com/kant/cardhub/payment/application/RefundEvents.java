package com.kant.cardhub.payment.application;

import com.kant.cardhub.notification.application.NotificationCommand;
import com.kant.cardhub.notification.application.NotificationService;
import com.kant.cardhub.notification.domain.NotificationType;
import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.payment.domain.Refund;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
public class RefundEvents {
    private final NotificationService notifications;

    public void publish(Order order, Refund refund) {
        for (var recipient : List.of(order.getBuyerId(), order.getSellerId())) {
            notifications.send(new NotificationCommand(recipient, NotificationType.REFUND_RESULT,
                    "환불 내역이 변경됐습니다.", "주문 내역에서 처리 상태를 확인해 주세요.", "ORDER", order.getId(),
                    "refund:" + refund.getId() + ":" + refund.getAttempt() + ":" + refund.getStatus() + ":" + recipient));
        }
    }
}
