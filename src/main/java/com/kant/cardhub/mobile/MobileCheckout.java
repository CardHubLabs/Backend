package com.kant.cardhub.mobile;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.operations.CheckoutPolicy;
import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.domain.OrderStatus;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/orders")
@RequiredArgsConstructor
public class MobileCheckout {
    private final JdbcTemplate db;
    private final OrderRepository orders;
    private final CheckoutPolicy checkout;
    private final ObjectMapper json;
    private final Clock clock;

    // The lock, order, listing reservations and replay record share one transaction.
    @Transactional
    public Order create(UUID buyer, String key, Object request, Supplier<Order> action) {
        if (key == null) return action.get();
        if (!key.matches("[A-Za-z0-9_.:-]{1,100}")) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        var hash = com.kant.cardhub.auth.application.TokenHash.sha256(
                request.getClass().getSimpleName() + ":" + json.writeValueAsString(request));
        db.queryForList("select pg_advisory_xact_lock(hashtextextended(?,0))", buyer + ":" + key);
        var previous = db.queryForList("select request_hash,order_id from checkout_requests where buyer_id=? and request_key=?",buyer,key);
        if (!previous.isEmpty()) {
            if (!hash.equals(previous.getFirst().get("request_hash"))) throw new BusinessException(ErrorCode.CONFLICT);
            return orders.findForReplay((UUID)previous.getFirst().get("order_id"),buyer).orElseThrow();
        }
        Order created = action.get();
        orders.flush();
        db.update("insert into checkout_requests(buyer_id,request_key,request_hash,order_id) values(?,?,?,?)",
                buyer,key,hash,created.getId());
        return created;
    }

    public record Attempt(UUID orderId, String tossOrderId, long amount, Instant expiresAt, String idempotencyKey) {}

    @PostMapping("/{id}/payment-attempts")
    @Transactional
    public ApiResponse<Attempt> attempt(@CurrentUserId UUID buyer, @PathVariable UUID id) {
        Order order = orders.findByIdForUpdate(id).orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        order.requireBuyer(buyer);
        checkout.requireOpen();
        if (order.getStatus()!=OrderStatus.PAYMENT_PENDING || order.isPaymentInFlight()
                || orders.hasIneligibleItems(id)
                || Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from payments where order_id=?)",Boolean.class,id)))
            throw new BusinessException(ErrorCode.ORDER_INVALID_STATE);
        if (!clock.instant().isBefore(order.getReservationExpiresAt())) throw new BusinessException(ErrorCode.RESERVATION_EXPIRED);
        db.update("insert into mobile_payment_attempts (id,order_id) values(?,?) on conflict(order_id) do nothing",UUID.randomUUID(),id);
        UUID attempt=db.queryForObject("select id from mobile_payment_attempts where order_id=?",UUID.class,id);
        return ApiResponse.success(new Attempt(id,order.getOrderNo(),order.getTotalAmount(),order.getReservationExpiresAt(),"app:"+attempt));
    }

    public void requireMatchingAttempt(UUID buyer, UUID order, String key) {
        if (!key.startsWith("app:")) return;
        if (!Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from mobile_payment_attempts a join orders o on o.id=a.order_id
                    where o.buyer_id=? and o.id=? and 'app:'||a.id::text=?)
                """,Boolean.class,buyer,order,key))) throw new BusinessException(ErrorCode.CONFLICT);
    }
}
