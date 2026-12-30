package com.kant.cardhub.payment.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "refunds")
public class Refund {

    @Id
    private UUID id;

    @Column(name = "order_id", nullable = false, unique = true)
    private UUID orderId;

    @Column(name = "payment_id", nullable = false)
    private UUID paymentId;

    @Column(name = "buyer_id", nullable = false)
    private UUID buyerId;

    @Column(nullable = false)
    private long amount;

    @Column(nullable = false, length = 500)
    private String reason;

    private int attempt = 1;
    private Instant requestedAt;
    @Column(name="decided_at") private Instant decidedAt;
    @Column(name="completed_at") private Instant completedAt;
    public Instant getDecidedAt(){return decidedAt;}
    public Instant getCompletedAt(){return completedAt;}
    private int processingCount;
    private boolean manualReviewRequired;

    public boolean isManualReviewRequired() { return manualReviewRequired; }
    public int getProcessingCount() { return processingCount; }
    public Instant getRequestedAt() { return requestedAt; }

    public boolean canRecover(Instant staleBefore, String actor) {
        if (manualReviewRequired || updatedAt.isAfter(staleBefore)) return false;
        return status==RefundStatus.UNKNOWN || status==RefundStatus.PROCESSING ||
            (status==RefundStatus.REQUESTED && ("SELLER".equals(actor) || "ADMIN".equals(actor)));
    }

    @Column(name = "decision_reason", length = 500)
    private String decisionReason;

    public int getAttempt() { return attempt; }
    public String getDecisionReason() { return decisionReason; }

    public void confirmNotRefunded(int expectedAttempt,int count,String reason, Instant now) {
        boolean stale=status==RefundStatus.PROCESSING && !updatedAt.isAfter(now.minusSeconds(120));
        if (!manualReviewRequired || attempt!=expectedAttempt || count!=processingCount
                || (status!=RefundStatus.UNKNOWN && !stale)) {
            throw new IllegalStateException("환불 시도와 최신 상태를 다시 확인해 주세요.");
        }
        status=RefundStatus.FAILED;
        providerCode="MANUAL_REFUND_REJECTED";
        manualReviewRequired=false;
        decisionReason=reason;
        decidedAt=now;
        updatedAt=now;
    }

    public void reject(String reason, Instant now) {
        if (status != RefundStatus.REQUESTED) throw new IllegalStateException("이미 처리 중인 환불입니다.");
        status = RefundStatus.FAILED;
        decisionReason = reason;
        decidedAt=now;
        updatedAt = now;
    }

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private RefundStatus status;

    @Column(name = "provider_code", length = 100)
    private String providerCode;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private long version;

    protected Refund() {
    }

    public static Refund request(UUID orderId, UUID paymentId, UUID buyerId, long amount, String reason, Instant now) {
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw new IllegalArgumentException("A refund reason of at most 500 characters is required");
        }
        Refund refund = new Refund();
        refund.id = UUID.randomUUID();
        refund.orderId = orderId;
        refund.paymentId = paymentId;
        refund.buyerId = buyerId;
        refund.amount = amount;
        refund.reason = reason;
        refund.status = RefundStatus.REQUESTED;
        refund.createdAt = now;
        refund.requestedAt = now;
        refund.updatedAt = now;
        return refund;
    }

    public void start(Instant now) {
        if (status == RefundStatus.PROCESSING && updatedAt.isAfter(now.minusSeconds(120))) {
            throw new IllegalStateException("이미 환불 처리 중입니다.");
        }
        if (status != RefundStatus.PROCESSING && status != RefundStatus.REQUESTED && status != RefundStatus.UNKNOWN) {
            throw new IllegalStateException("Refund cannot be started from " + status);
        }
        processingCount++;
        manualReviewRequired = processingCount >= 10;
        status = RefundStatus.PROCESSING;
        if(decidedAt==null) decidedAt=now;
        updatedAt = now;
    }

    public void retry(String reason, Instant now) {
        if (status != RefundStatus.FAILED) {
            throw new IllegalStateException("Only a failed refund can be requested again");
        }
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw new IllegalArgumentException("A refund reason of at most 500 characters is required");
        }
        this.reason = reason;
        this.status = RefundStatus.REQUESTED;
        this.providerCode = null;
        this.decisionReason = null;
        this.attempt++;
        this.requestedAt = now;
        decidedAt=null;
        completedAt=null;
        this.processingCount = 0;
        this.manualReviewRequired = false;
        this.updatedAt = now;
    }

    public void approve(String code, Instant now) {
        requireResolving();
        manualReviewRequired = false;
        status = RefundStatus.APPROVED;
        completedAt=now;
        providerCode = code;
        updatedAt = now;
    }

    public void fail(String code, Instant now) {
        requireResolving();
        manualReviewRequired = false;
        status = RefundStatus.FAILED;
        providerCode = code;
        updatedAt = now;
    }

    public void unknown(String code, Instant now) {
        requireResolving();
        status = RefundStatus.UNKNOWN;
        providerCode = code;
        updatedAt = now;
    }

    private void requireResolving() {
        if (status != RefundStatus.PROCESSING) {
            throw new IllegalStateException("Refund is not being resolved");
        }
    }

    public UUID getId() { return id; }
    public UUID getOrderId() { return orderId; }
    public UUID getPaymentId() { return paymentId; }
    public UUID getBuyerId() { return buyerId; }
    public long getAmount() { return amount; }
    public String getReason() { return reason; }
    public RefundStatus getStatus() { return status; }
}
