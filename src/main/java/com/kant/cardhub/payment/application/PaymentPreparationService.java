package com.kant.cardhub.payment.application;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import com.kant.cardhub.payment.domain.Payment;
import com.kant.cardhub.payment.domain.PaymentStatus;
import com.kant.cardhub.payment.infrastructure.PaymentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;

@Service
public class PaymentPreparationService {

    private final PaymentRepository paymentRepository;
    private final OrderRepository orderRepository;
    private final Clock clock;
    private final com.kant.cardhub.user.application.TradeEligibility eligibility;
    private final com.kant.cardhub.operations.CheckoutPolicy checkout;

    public PaymentPreparationService(PaymentRepository paymentRepository, OrderRepository orderRepository, Clock clock,
                                     com.kant.cardhub.operations.CheckoutPolicy checkout,
                                     com.kant.cardhub.user.application.TradeEligibility eligibility) {
        this.eligibility = eligibility;
        this.checkout = checkout;
        this.paymentRepository = paymentRepository;
        this.orderRepository = orderRepository;
        this.clock = clock;
    }

    // This exception occurs before any payment is created. Preserve the reason even if the shop reopens.
    private static final class CheckoutBlocked extends BusinessException {
        CheckoutBlocked(ErrorCode code) { super(code); }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW,noRollbackFor=CheckoutBlocked.class)
    public Preparation prepare(PaymentCommand command) {
        Payment sameRequest = paymentRepository
                .findByIdempotencyKeyForUpdate(command.idempotencyKey())
                .or(() -> paymentRepository.findByIdempotencyKey(command.idempotencyKey()))
                .orElse(null);
        if (sameRequest != null) {
            if (!sameRequest.requestMatches(
                    command.orderId(), command.buyerId(), command.paymentKey(), command.tossOrderId(), command.amount())) {
                throw new BusinessException(
                        ErrorCode.CONFLICT,
                        "An idempotency key cannot be reused with different payment data");
            }
            return new Preparation(sameRequest.getId(), sameRequest.getStatus(), false);
        }
        var existing=paymentRepository.findByOrderId(command.orderId()).orElse(null);
        if (existing!=null) {
            throw new BusinessException(existing.getStatus()==PaymentStatus.UNKNOWN || existing.getStatus()==PaymentStatus.CONFIRMING
                    ? ErrorCode.PAYMENT_IN_PROGRESS : ErrorCode.PAYMENT_ALREADY_PROCESSED);
        }

        Order order = orderRepository.findByIdForUpdate(command.orderId())
                .orElseThrow(() -> new IllegalArgumentException("Order not found: " + command.orderId()));
        if (!order.getOrderNo().equals(command.tossOrderId())) {
            throw new IllegalArgumentException("tossOrderId must match the server-issued orderNo");
        }
        order.requireBuyer(command.buyerId());
        if (order.isPaymentInFlight()) throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
        if (order.getStatus()!=com.kant.cardhub.order.domain.OrderStatus.PAYMENT_PENDING)
            throw new BusinessException(ErrorCode.ORDER_INVALID_STATE);
        if (!clock.instant().isBefore(order.getReservationExpiresAt())) throw new BusinessException(ErrorCode.RESERVATION_EXPIRED);
        if (checkout.blocked() || orderRepository.hasIneligibleItems(order.getId())
                || !eligibility.status(order.getBuyerId(),false).eligible()
                || !eligibility.status(order.getSellerId(),true).eligible()) {
            ErrorCode reason=checkout.blocked()?ErrorCode.CHECKOUT_DISABLED:ErrorCode.SELLER_NOT_READY;
            order.markBlocked(reason.name());
            throw new CheckoutBlocked(reason);
        }
        order.beginPayment(command.buyerId(), command.amount(), clock.instant());
        Payment payment = Payment.prepare(
                order.getId(), command.buyerId(), command.idempotencyKey(), command.paymentKey(),
                command.tossOrderId(), command.amount(), clock.instant());
        paymentRepository.save(payment);
        return new Preparation(payment.getId(), PaymentStatus.CONFIRMING, true,
                order.getItems().size()>1 && orderRepository.isBusinessOrder(order.getId()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public RetryAttempt prepareReconcile(java.util.UUID paymentId) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new IllegalArgumentException("Payment not found: " + paymentId));
        if (payment.getStatus() != PaymentStatus.UNKNOWN
                && payment.getStatus() != PaymentStatus.CONFIRMING) {
            return new RetryAttempt(payment, false);
        }
        var now=clock.instant();
        if (payment.isManualReviewRequired()
                || (payment.getStatus()==PaymentStatus.CONFIRMING
                    && payment.getLastConfirmAttemptAt().isAfter(now.minusSeconds(120)))
                || (payment.getNextReconcileAt()!=null && payment.getNextReconcileAt().isAfter(now))) {
            return new RetryAttempt(payment, false);
        }
        payment.beginReconcileAttempt(now);
        return new RetryAttempt(payment, true);
    }

    public record Preparation(java.util.UUID paymentId, PaymentStatus status, boolean callGateway, boolean requiresPartial) {
        public Preparation(java.util.UUID paymentId, PaymentStatus status, boolean callGateway) {
            this(paymentId,status,callGateway,false);
        }
    }

    public record RetryAttempt(Payment payment, boolean callGateway) {
    }
}
