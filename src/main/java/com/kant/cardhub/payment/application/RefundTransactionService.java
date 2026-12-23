package com.kant.cardhub.payment.application;

import com.kant.cardhub.operations.SettlementService;
import com.kant.cardhub.order.application.OrderApplicationService;
import com.kant.cardhub.order.application.port.ListingReservationPort;
import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import com.kant.cardhub.payment.application.port.PaymentGateway;
import com.kant.cardhub.payment.application.port.RefundTradePort;
import com.kant.cardhub.payment.domain.Payment;
import com.kant.cardhub.payment.domain.Refund;
import com.kant.cardhub.payment.domain.RefundStatus;
import com.kant.cardhub.payment.infrastructure.PaymentRepository;
import com.kant.cardhub.payment.infrastructure.RefundRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.List;
import org.springframework.data.domain.PageRequest;
import java.time.Duration;

@Service
@lombok.RequiredArgsConstructor
public class RefundTransactionService {

    private final RefundRepository refundRepository;
    private final PaymentRepository paymentRepository;
    private final OrderRepository orderRepository;
    private final ListingReservationPort listingReservationPort;
    private final ObjectProvider<RefundTradePort> refundTradePort;
    private final Clock clock;

    private final SettlementService settlements;
    private final RefundEvents events;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PreparedRefund prepare(UUID refundId) {
        return prepare(refundId,false);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PreparedRefund prepare(UUID refundId, boolean recovery) {
        Refund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new IllegalArgumentException("Refund not found: " + refundId));
        var now=clock.instant();
        if (recovery) {
            var order=orderRepository.findById(refund.getOrderId()).orElseThrow();
            // Recheck after taking the lock. A new request can reuse the same refund ID.
            if (!refund.canRecover(now.minusSeconds(120),order.getRefundActor())) return null;
        }
        refund.start(now);
        Payment payment = paymentRepository.findById(refund.getPaymentId()).orElseThrow();
        return new PreparedRefund(payment.getPaymentKey(), payment.getTossOrderId(), refund.getAmount(), refund.getReason(), refund.getAttempt());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public RefundStatus finalizeRefund(UUID refundId, int attempt, PaymentGateway.PaymentGatewayResult result) {
        Refund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new IllegalArgumentException("Refund not found: " + refundId));
        if (refund.getAttempt() != attempt || refund.getStatus() != RefundStatus.PROCESSING) {
            return refund.getStatus();
        }
        Instant now = clock.instant();
        switch (result.status()) {
            case APPROVED -> {
                Order order = orderRepository.findByIdForUpdate(refund.getOrderId()).orElseThrow();
                refund.approve(result.providerCode(), now);
                order.markRefunded(now);
                if ("BUYER".equals(order.getRefundActor())) {
                    listingReservationPort.reactivateSold(OrderApplicationService.listingIds(order));
                } else {
                    listingReservationPort.hideSold(OrderApplicationService.listingIds(order));
                }
                settlements.reverse(order.getId());
                events.publish(order, refund);
                RefundTradePort tradePort = refundTradePort.getIfAvailable();
                if (tradePort != null) {
                    tradePort.excludeOrder(order.getId(), "REFUNDED", now);
                }
            }
            case DECLINED -> {
                Order order = orderRepository.findByIdForUpdate(refund.getOrderId()).orElseThrow();
                refund.fail(result.providerCode(), now);
                order.rejectRefund(now);
                events.publish(order, refund);
            }
            case UNKNOWN -> refund.unknown(result.providerCode(), now);
        }
        return refund.getStatus();
    }

    @Transactional(readOnly = true)
    public List<UUID> findRecoverable(int limit) {
        return refundRepository.findRecoverableIds(
                clock.instant().minus(Duration.ofMinutes(2)),
                PageRequest.of(0, limit));
    }

    public record PreparedRefund(String paymentKey, String orderId, long amount, String reason, int attempt) {
    }
}
