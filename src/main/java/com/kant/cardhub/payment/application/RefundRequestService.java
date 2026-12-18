package com.kant.cardhub.payment.application;

import com.kant.cardhub.operations.MarketAudit;
import com.kant.cardhub.operations.SettlementService;
import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import com.kant.cardhub.payment.domain.Payment;
import com.kant.cardhub.payment.domain.PaymentStatus;
import com.kant.cardhub.payment.domain.Refund;
import com.kant.cardhub.payment.infrastructure.PaymentRepository;
import com.kant.cardhub.payment.infrastructure.RefundRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

@Service
@lombok.RequiredArgsConstructor
public class RefundRequestService {

    private final OrderRepository orderRepository;
    private final PaymentRepository paymentRepository;
    private final RefundRepository refundRepository;
    private final Clock clock;

    private final SettlementService settlements;
    private final MarketAudit audit;
    private final RefundEvents events;

    private Order lock(UUID orderId) {
        return orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Order not found"));
    }

    @Transactional
    public Refund request(UUID buyerId, UUID orderId, String reason) {
        Order order = lock(orderId);
        order.requestRefund(buyerId, clock.instant());
        return register(order, reason);
    }

    @Transactional
    public Refund cancelSale(UUID sellerId, UUID orderId, String reason) {
        Order order = lock(orderId);
        order.cancelSale(sellerId, clock.instant());
        return register(order, reason);
    }

    @Transactional
    public Refund adminRefund(UUID actor, UUID orderId, String reason) {
        Order order = lock(orderId);
        if (order.getBuyerId().equals(actor) || order.getSellerId().equals(actor)) throw new SecurityException();
        settlements.requireRefundable(orderId);
        order.requestAdminRefund(clock.instant());
        settlements.freeze(orderId, "REFUND_REQUESTED");
        audit.record(actor, "ORDER_REFUND", orderId, reason);
        return register(order, reason);
    }

    @Transactional
    public void reject(UUID actor, UUID id, String reason) {
        Refund refund = refundRepository.findByIdForUpdate(id).orElseThrow(IllegalArgumentException::new);
        refund.reject(reason, clock.instant());
        Order order = lock(refund.getOrderId());
        if (order.getBuyerId().equals(actor) || order.getSellerId().equals(actor)) throw new SecurityException();
        order.rejectRefund(clock.instant());
        audit.record(actor, "REFUND_REJECT", id, reason);
        events.publish(order, refund);
    }

    private Refund register(Order order, String reason) {
        UUID orderId = order.getId();
        Payment payment = paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new IllegalStateException("Approved payment not found"));
        if (payment.getStatus() != PaymentStatus.APPROVED) {
            throw new IllegalStateException("Only an approved payment can be refunded");
        }
        Refund existing = refundRepository.findByOrderIdForUpdate(orderId).orElse(null);
        if (existing != null) {
            if (existing.getStatus() != com.kant.cardhub.payment.domain.RefundStatus.FAILED) {
                throw new IllegalStateException("A refund already exists for this order");
            }
            existing.retry(reason, clock.instant());
            events.publish(order, existing);
            return existing;
        }
        Refund created = refundRepository.save(Refund.request(
                orderId, payment.getId(), order.getBuyerId(), payment.getAmount(), reason, clock.instant()));
        events.publish(order, created);
        return created;
    }

    @Transactional(readOnly = true)
    public Refund findForOrder(UUID orderId) {
        return refundRepository.findByOrderId(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Refund not found for order: " + orderId));
    }

    @Transactional(readOnly = true)
    public Refund findForBuyer(UUID buyerId, UUID orderId) {
        Refund refund = findForOrder(orderId);
        if (!refund.getBuyerId().equals(buyerId)) {
            throw new SecurityException("Only the buyer may view refund status");
        }
        return refund;
    }
}
