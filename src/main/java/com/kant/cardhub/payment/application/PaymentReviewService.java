package com.kant.cardhub.payment.application;

import com.kant.cardhub.operations.MarketAudit;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import com.kant.cardhub.payment.application.port.PaymentGateway;
import com.kant.cardhub.payment.domain.Payment;
import com.kant.cardhub.payment.infrastructure.PaymentRepository;
import com.kant.cardhub.payment.infrastructure.RefundRepository;
import java.time.Clock;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class PaymentReviewService {
    private final PaymentGateway gateway;
    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final OrderRepository orders;
    private final PaymentFinalizationService finalization;
    private final RefundEvents events;
    private final MarketAudit audit;
    private final TransactionTemplate tx;
    private final Clock clock;

    private PaymentGateway.Review inspect(UUID actor,Payment payment) {
        var order=orders.findById(payment.getOrderId()).orElseThrow();
        if (actor.equals(order.getBuyerId()) || actor.equals(order.getSellerId())) throw new SecurityException();
        return gateway.inspect(payment.getPaymentKey(),order.getOrderNo(),order.getTotalAmount());
    }

    public void paymentFailure(UUID actor,UUID id,int attempt,String reference,String reason) {
        var payment=payments.findById(id).orElseThrow(IllegalArgumentException::new);
        if (!payment.isManualReviewRequired() || payment.getConfirmAttemptCount()!=attempt)
            throw new IllegalStateException("결제 검토 상태를 확인해 주세요.");
        var result=inspect(actor,payment);
        finalization.confirmFailure(actor,id,attempt,reference,reason,result);
    }

    public void refundFailure(UUID actor,UUID id,int attempt,int count,String reference,String reason) {
        var snapshot=refunds.findById(id).orElseThrow(IllegalArgumentException::new);
        if (!snapshot.isManualReviewRequired() || snapshot.getAttempt()!=attempt || snapshot.getProcessingCount()!=count)
            throw new IllegalStateException("환불 상태가 변경되었습니다.");
        var payment=payments.findById(snapshot.getPaymentId()).orElseThrow();
        if (snapshot.getAmount()!=payment.getAmount() || !snapshot.getOrderId().equals(payment.getOrderId())
                || inspect(actor,payment)!=PaymentGateway.Review.FULL_BALANCE)
            throw new IllegalStateException("승인 원금이 그대로 남아 있는지 확인할 수 없습니다.");
        // Network I/O finished before taking locks. A resubmission reuses the refund ID.
        tx.executeWithoutResult(unused -> {
            var refund=refunds.findByIdForUpdate(id).orElseThrow();
            var order=orders.findByIdForUpdate(refund.getOrderId()).orElseThrow();
            var now=clock.instant();
            refund.confirmNotRefunded(attempt,count,reason,now);
            order.rejectRefund(now);
            audit.record(actor,"REFUND_FAILURE_VERIFIED",id,"#"+attempt+"/"+count+" "+reference+" / "+reason);
            events.publish(order,refund);
        });
    }
}
