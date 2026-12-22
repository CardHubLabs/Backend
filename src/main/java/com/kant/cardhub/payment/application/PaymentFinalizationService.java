package com.kant.cardhub.payment.application;

import com.kant.cardhub.order.application.CommerceEventPublisher;
import com.kant.cardhub.order.application.OrderApplicationService;
import com.kant.cardhub.order.application.port.CommerceEvent;
import com.kant.cardhub.order.application.port.CommerceEventType;
import com.kant.cardhub.order.application.port.ListingReservationPort;
import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import com.kant.cardhub.payment.application.port.PaymentGateway;
import com.kant.cardhub.payment.domain.Payment;
import com.kant.cardhub.payment.domain.PaymentMethod;
import com.kant.cardhub.payment.infrastructure.PaymentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

@Service
public class PaymentFinalizationService {

    private final PaymentRepository paymentRepository;
    private final OrderRepository orderRepository;
    private final ListingReservationPort listingReservationPort;
    private final CommerceEventPublisher eventPublisher;
    private final Clock clock;
    private final com.kant.cardhub.operations.MarketAudit audit;

    public PaymentFinalizationService(
            PaymentRepository paymentRepository,
            OrderRepository orderRepository,
            ListingReservationPort listingReservationPort,
            CommerceEventPublisher eventPublisher,
            com.kant.cardhub.operations.MarketAudit audit,
            Clock clock
    ) {
        this.paymentRepository = paymentRepository;
        this.orderRepository = orderRepository;
        this.listingReservationPort = listingReservationPort;
        this.eventPublisher = eventPublisher;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PaymentResult finalizeResult(java.util.UUID paymentId, PaymentGateway.PaymentGatewayResult gatewayResult) {
        return apply(paymentId,gatewayResult);
    }

    private PaymentResult apply(java.util.UUID paymentId, PaymentGateway.PaymentGatewayResult gatewayResult) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new IllegalArgumentException("Payment not found: " + paymentId));
        if (payment.getStatus() == com.kant.cardhub.payment.domain.PaymentStatus.APPROVED
                || payment.getStatus() == com.kant.cardhub.payment.domain.PaymentStatus.FAILED) {
            return toResult(payment);
        }
        Order order = orderRepository.findByIdForUpdate(payment.getOrderId())
                .orElseThrow(() -> new IllegalStateException("Payment order no longer exists"));
        Instant now = clock.instant();
        if (gatewayResult.status()==PaymentGateway.ResultStatus.DECLINED && gatewayResult.identityValidationRequired()
                && !payment.providerIdentityMatches(gatewayResult.paymentKey(),gatewayResult.orderId(),gatewayResult.totalAmount())) {
            payment.requireManualReview("PROVIDER_IDENTITY_MISMATCH",now);
            return toResult(payment);
        }
        switch (gatewayResult.status()) {
            case APPROVED -> {
                PaymentMethod providerMethod = PaymentMethod.fromProvider(gatewayResult.method());
                boolean invalidProviderIdentity = gatewayResult.identityValidationRequired()
                        && (!payment.providerIdentityMatches(
                        gatewayResult.paymentKey(), gatewayResult.orderId(), gatewayResult.totalAmount())
                        || providerMethod == null
                        || (providerMethod == PaymentMethod.EASY_PAY
                        && (gatewayResult.easyPayProvider() == null
                        || gatewayResult.easyPayProvider().isBlank())));
                if (invalidProviderIdentity) {
                    payment.unknown(
                            "PROVIDER_IDENTITY_MISMATCH", gatewayResult.providerStatus(),
                            gatewayResult.method(), gatewayResult.easyPayProvider(), now, true);
                    return toResult(payment);
                }
                listingReservationPort.markSold(OrderApplicationService.listingIds(order), order.getId());
                payment.approve(
                        gatewayResult.providerCode(), gatewayResult.providerStatus(),
                        gatewayResult.method(), gatewayResult.easyPayProvider(),
                        gatewayResult.approvedAt(), now);
                order.markPaid(now);
                eventPublisher.publish(CommerceEvent.orderEvent(
                        CommerceEventType.PAYMENT_DONE, order.getBuyerId(), order.getId(), now));
                eventPublisher.publish(CommerceEvent.orderEvent(
                        CommerceEventType.SALE_MADE, order.getSellerId(), order.getId(), now));
            }
            case DECLINED -> {
                payment.fail(gatewayResult.providerCode(), now);
                order.cancelAfterDefinitivePaymentFailure(now);
                listingReservationPort.releaseOwned(OrderApplicationService.listingIds(order), order.getId());
            }
            case UNKNOWN -> payment.unknown(
                    gatewayResult.providerCode(), gatewayResult.providerStatus(),
                    gatewayResult.method(), gatewayResult.easyPayProvider(), now, false);
        }
        return toResult(payment);
    }

    // A 404 is insufficient. The reviewer must supply the separate provider investigation reference.
    @Transactional
    public void confirmFailure(java.util.UUID actor, java.util.UUID id, int attempt, String reference, String reason) {
        var payment=paymentRepository.findByIdForUpdate(id).orElseThrow(IllegalArgumentException::new);
        var order=orderRepository.findByIdForUpdate(payment.getOrderId()).orElseThrow();
        if (actor.equals(order.getSellerId()) || actor.equals(order.getBuyerId())) throw new SecurityException();
        if (!payment.isManualReviewRequired() || payment.getConfirmAttemptCount()!=attempt || attempt<10
                || !"NOT_FOUND_PAYMENT".equals(payment.getProviderCode())
                || payment.getStatus()!=com.kant.cardhub.payment.domain.PaymentStatus.UNKNOWN
                || clock.instant().isBefore(order.getReservationExpiresAt())
                || reference==null || reference.isBlank() || reason==null || reason.isBlank())
            throw new IllegalStateException("예약 만료, 결제사 확인과 수동 검토 대상 여부를 확인해 주세요.");
        audit.record(actor,"PAYMENT_FAILURE_VERIFIED",id,reference+" / "+reason);
        apply(id,PaymentGateway.PaymentGatewayResult.declined("MANUAL_PROVIDER_FAILURE"));
    }

    private static PaymentResult toResult(Payment payment) {
        return new PaymentResult(payment.getId(), payment.getOrderId(), payment.getStatus());
    }
}
