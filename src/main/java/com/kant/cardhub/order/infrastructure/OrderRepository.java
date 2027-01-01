package com.kant.cardhub.order.infrastructure;

import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.domain.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID> {
    @Query("select o from CommerceOrder o left join fetch o.items where o.id=:id and o.buyerId=:buyer")
    Optional<Order> findForReplay(UUID id,UUID buyer);

    @Query(value="select exists(select 1 from business_orders where order_id=?1)",nativeQuery=true)
    boolean isBusinessOrder(UUID orderId);


    @Query(value="""
            select exists(select 1 from order_items i join listings l on l.id=i.listing_id
              where i.order_id=:id and (l.status<>'RESERVED' or l.reservation_order_id is distinct from i.order_id
                or not exists(select 1 from eligible_listings e where e.id=l.id)))
            """,nativeQuery=true)
    boolean hasIneligibleItems(UUID id);

    @Query(value="""
            select count(*) >= 5 or count(*) filter(where seller_id=:seller) > 0
            from orders where buyer_id=:buyer and status='PAYMENT_PENDING'
            """, nativeQuery=true)
    boolean atReservationLimit(UUID buyer, UUID seller);

    // The fifth event starts a full hour of cooldown even as earlier events age out.
    @Query(value="""
            select exists(select 1 from (
                select unpaid_ended_at as ended,
                       lag(unpaid_ended_at,4) over (order by unpaid_ended_at,id) as first_ended
                from orders where buyer_id=:buyer and unpaid_ended_at>:since and unpaid_ended_at<=:now
            ) recent where ended>:cutoff and first_ended>ended-interval '1 hour')
            """,nativeQuery=true)
    boolean coolingDown(UUID buyer, Instant since, Instant cutoff, Instant now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from CommerceOrder o where o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") UUID id);

    @Query("select o.id from CommerceOrder o where o.status = :status and o.paymentInFlight = false and o.reservationExpiresAt <= :now order by o.reservationExpiresAt")
    List<UUID> findExpirableIds(@Param("status") OrderStatus status, @Param("now") Instant now, Pageable pageable);

    List<Order> findByBuyerIdAndStatusOrderByCreatedAtDescIdDesc(UUID buyerId,OrderStatus status,Pageable page);
    List<Order> findBySellerIdAndStatusOrderByCreatedAtDescIdDesc(UUID sellerId,OrderStatus status,Pageable page);
    List<Order> findByBuyerIdOrderByCreatedAtDesc(UUID buyerId, Pageable pageable);

    List<Order> findBySellerIdOrderByCreatedAtDesc(UUID sellerId, Pageable pageable);
}
