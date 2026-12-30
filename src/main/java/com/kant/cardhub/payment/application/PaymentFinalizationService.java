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
            return PaymentResult.from(payment);
        }
        Order order = orderRepository.findByIdForUpdate(payment.getOrderId())
                .orElseThrow(() -> new IllegalStateException("Payment order no longer exists"));
        Instant now = clock.instant();
        boolean heldForReview="PROVIDER_IDENTITY_MISMATCH".equals(payment.getProviderCode())
                || "UNSUPPORTED_PAYMENT_METHOD".equals(payment.getProviderCode());
        if (heldForReview && gatewayResult.status()!=PaymentGateway.ResultStatus.APPROVED) {
            // An operator's refresh must not release a previously disputed charge.
            payment.requireManualReview(payment.getProviderCode(),now);
            return PaymentResult.from(payment);
        }
        if (gatewayResult.status()!=PaymentGateway.ResultStatus.APPROVED && gatewayResult.identityValidationRequired()
                && !payment.providerIdentityMatches(gatewayResult.paymentKey(),gatewayResult.orderId(),gatewayResult.totalAmount())) {
            payment.requireManualReview("PROVIDER_IDENTITY_MISMATCH",now);
            return PaymentResult.from(payment);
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
                    String problem=payment.providerIdentityMatches(gatewayResult.paymentKey(),gatewayResult.orderId(),
                            gatewayResult.totalAmount()) ? "UNSUPPORTED_PAYMENT_METHOD" : "PROVIDER_IDENTITY_MISMATCH";
                    payment.unknown(
                            problem, gatewayResult.providerStatus(),
                            gatewayResult.method(), gatewayResult.easyPayProvider(), now, true);
                    return PaymentResult.from(payment);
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
            case DECLINED -> failAndRelease(payment,order,gatewayResult.providerCode(),now);
            case UNKNOWN -> payment.unknown(
                    gatewayResult.providerCode(), gatewayResult.providerStatus(),
                    gatewayResult.method(), gatewayResult.easyPayProvider(), now, false);
        }
        return PaymentResult.from(payment);
    }

    @Transactional
    public void confirmFailure(java.util.UUID actor, java.util.UUID id, int attempt, String reference, String reason,
                               PaymentGateway.Review observed) {
        var payment=paymentRepository.findByIdForUpdate(id).orElseThrow(IllegalArgumentException::new);
        var order=orderRepository.findByIdForUpdate(payment.getOrderId()).orElseThrow();
        if (actor.equals(order.getSellerId()) || actor.equals(order.getBuyerId())) throw new SecurityException();
        boolean verified=switch (observed) {
            case MISSING -> attempt>=10 && "NOT_FOUND_PAYMENT".equals(payment.getProviderCode());
            case OTHER_ORDER -> "PROVIDER_IDENTITY_MISMATCH".equals(payment.getProviderCode());
            case UNAPPROVED, FULLY_CANCELED -> true;
            default -> false;
        };
        if (!verified || !payment.isManualReviewRequired() || payment.getConfirmAttemptCount()!=attempt
                || payment.getStatus()!=com.kant.cardhub.payment.domain.PaymentStatus.UNKNOWN
                || clock.instant().isBefore(order.getReservationExpiresAt())
                || reference==null || reference.isBlank() || reason==null || reason.isBlank())
            throw new IllegalStateException("예약 만료, 결제사 확인과 수동 검토 대상 여부를 확인해 주세요.");
        audit.record(actor,"PAYMENT_FAILURE_VERIFIED",id,observed+" #"+attempt+" "+reference+" / "+reason);
        var now=clock.instant();
        failAndRelease(payment,order,"MANUAL_PROVIDER_FAILURE",now);
        if(observed==PaymentGateway.Review.MISSING || observed==PaymentGateway.Review.OTHER_ORDER)
            order.invalidProviderKey(now);
    }

    private void failAndRelease(Payment payment,Order order,String code,Instant now) {
        payment.fail(code,now);
        order.cancelAfterDefinitivePaymentFailure(now);
        listingReservationPort.releaseOwned(OrderApplicationService.listingIds(order),order.getId());
    }

}
