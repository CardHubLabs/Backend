package com.kant.cardhub.payment.application;

import com.kant.cardhub.payment.application.port.PaymentGateway;
import com.kant.cardhub.payment.domain.RefundStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;

@Service
public class RefundProcessingService {

    private final RefundTransactionService transactionService;
    private final PaymentGateway paymentGateway;

    public RefundProcessingService(RefundTransactionService transactionService, PaymentGateway paymentGateway) {
        this.transactionService = transactionService;
        this.paymentGateway = paymentGateway;
    }

    public RefundStatus approve(UUID refundId) {
        return execute(refundId,transactionService.prepare(refundId));
    }

    public void recover(UUID refundId) {
        var prepared=transactionService.prepare(refundId,true);
        if (prepared!=null) execute(refundId,prepared);
    }

    private RefundStatus execute(UUID refundId,RefundTransactionService.PreparedRefund prepared) {
        PaymentGateway.PaymentGatewayResult result;
        try {
            result = paymentGateway.cancel(new PaymentGateway.CancelRequest(
                    prepared.paymentKey(), prepared.orderId(), prepared.amount(), prepared.reason(), "refund:" + refundId + (prepared.attempt() == 1 ? "" : ":" + prepared.attempt())));
        } catch (RuntimeException exception) {
            result = PaymentGateway.PaymentGatewayResult.unknown("GATEWAY_CANCEL_FAILED");
        }
        return transactionService.finalizeRefund(refundId, prepared.attempt(), result);
    }

    @Transactional(readOnly = true)
    public List<UUID> findRecoverable(int limit) {
        return transactionService.findRecoverable(Math.max(1, Math.min(limit, 500)));
    }
}
