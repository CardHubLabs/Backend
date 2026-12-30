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
        String actor=order.getRefundActor();
        String subject=order.getItems().isEmpty()?"":order.getItems().getFirst().getListingTitle();
        String title=switch(refund.getStatus()) {
            case REQUESTED -> "SELLER".equals(actor)?"판매자가 거래를 취소했습니다.":
                    "BUYER".equals(actor)?"구매자가 환불을 요청했습니다. 발송하지 마세요.":"운영자가 환불을 요청했습니다.";
            case PROCESSING -> "결제 취소가 진행 중입니다.";
            case APPROVED -> "환불이 완료됐습니다.";
            case FAILED -> "환불이 완료되지 않았습니다.";
            case UNKNOWN -> "결제사에서 환불 결과를 확인 중입니다.";
        };
        for (var recipient : List.of(order.getBuyerId(), order.getSellerId())) {
            if(refund.getStatus()==com.kant.cardhub.payment.domain.RefundStatus.REQUESTED &&
                    (("BUYER".equals(actor) && recipient.equals(order.getBuyerId())) ||
                     ("SELLER".equals(actor) && recipient.equals(order.getSellerId())))) continue;
            notifications.send(new NotificationCommand(recipient, NotificationType.REFUND_RESULT,
                    title, order.getOrderNo()+" · "+subject+" · 주문 내역에서 환불 상태를 확인해 주세요.", "ORDER", order.getId(),
                    "refund:" + refund.getId() + ":" + refund.getAttempt() + ":" + refund.getStatus() + ":" + recipient));
        }
    }
}
