package com.kant.cardhub.payment.application;

import com.kant.cardhub.payment.domain.PaymentStatus;

import java.util.UUID;

public record PaymentResult(UUID paymentId, UUID orderId, PaymentStatus status, boolean manualReviewRequired,
                            java.time.Instant nextReconcileAt) {
    public static PaymentResult from(com.kant.cardhub.payment.domain.Payment payment) {
        return new PaymentResult(payment.getId(),payment.getOrderId(),payment.getStatus(),
                payment.isManualReviewRequired(),payment.getNextReconcileAt());
    }
}
