package com.kant.cardhub.payment.application.port;

import java.time.Instant;

public interface PaymentGateway {

    PaymentGatewayResult confirm(ConfirmRequest request);

    PaymentGatewayResult lookup(String paymentKey);

    enum Review { MISSING, UNAPPROVED, OTHER_ORDER, FULLY_CANCELED, FULL_BALANCE, UNRESOLVED }

    /** Read-only investigation. No confirm or cancellation request may be issued here. */
    default Review inspect(String key,String orderId,long amount) { return Review.UNRESOLVED; }

    PaymentGatewayResult cancel(CancelRequest request);

    default boolean supportsItemRefund(String key,String orderNo,long total) { return false; }

    record ItemCancel(String key,String orderNo,long total,long amount,long remaining,String ticket) {}
    record ItemReceipt(String transactionKey,Instant completedAt) {}
    // A missing or unverified receipt remains pending and must never affect balances.
    default ItemReceipt cancelItems(ItemCancel request) { return null; }
    /** Recovery can only read an existing receipt. Never issue another cancellation. */
    default ItemReceipt lookupItemRefund(ItemCancel request) { return null; }

    record ConfirmRequest(
            String paymentKey,
            String tossOrderId,
            long amount,
            String idempotencyKey
    ) {
    }

    record CancelRequest(
            String paymentKey,
            String orderId,
            long amount,
            String reason,
            String idempotencyKey
    ) {
    }

    enum ResultStatus {
        APPROVED,
        DECLINED,
        UNKNOWN
    }

    record PaymentGatewayResult(
            ResultStatus status,
            String providerCode,
            Instant approvedAt,
            String paymentKey,
            String orderId,
            Long totalAmount,
            String method,
            String easyPayProvider,
            String providerStatus,
            boolean identityValidationRequired
    ) {
        public PaymentGatewayResult(ResultStatus status, String providerCode, Instant approvedAt) {
            this(status, providerCode, approvedAt, null, null, null, null, null, null, false);
        }

        public static PaymentGatewayResult approved(String code, Instant at) {
            return new PaymentGatewayResult(ResultStatus.APPROVED, code, at);
        }

        public static PaymentGatewayResult providerApproved(
                String code,
                Instant at,
                String paymentKey,
                String orderId,
                Long totalAmount,
                String method,
                String easyPayProvider,
                String providerStatus
        ) {
            return new PaymentGatewayResult(
                    ResultStatus.APPROVED, code, at, paymentKey, orderId, totalAmount,
                    method, easyPayProvider, providerStatus, true);
        }

        public static PaymentGatewayResult declined(String code) {
            return new PaymentGatewayResult(ResultStatus.DECLINED, code, null);
        }

        public static PaymentGatewayResult unknown(String code) {
            return new PaymentGatewayResult(ResultStatus.UNKNOWN, code, null);
        }

        public static PaymentGatewayResult providerUnknown(
                String code,
                String paymentKey,
                String orderId,
                Long totalAmount,
                String method,
                String easyPayProvider,
                String providerStatus
        ) {
            return new PaymentGatewayResult(
                    ResultStatus.UNKNOWN, code, null, paymentKey, orderId, totalAmount,
                    method, easyPayProvider, providerStatus, true);
        }
    }
}
