package com.kant.cardhub.payment.infrastructure;

import com.kant.cardhub.payment.domain.Refund;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RefundRepository extends JpaRepository<Refund, UUID> {
    Optional<Refund> findByOrderId(UUID orderId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Refund r where r.orderId = :orderId")
    Optional<Refund> findByOrderIdForUpdate(@Param("orderId") UUID orderId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Refund r where r.id = :id")
    Optional<Refund> findByIdForUpdate(@Param("id") UUID id);

    @Query(value="""
        select r.id from refunds r join orders o on o.id=r.order_id
        where not r.manual_review_required and r.updated_at <= :staleBefore
          and (r.status in ('UNKNOWN','PROCESSING') or
              (r.status='REQUESTED' and o.refund_actor in ('SELLER','ADMIN')))
        order by r.updated_at,r.id
        """,nativeQuery=true)
    List<UUID> findRecoverableIds(
            @Param("staleBefore") java.time.Instant staleBefore,
            Pageable pageable);
}
