package com.kant.cardhub.trade.infrastructure;

import com.kant.cardhub.trade.domain.Trade;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TradeRepository extends JpaRepository<Trade, UUID> {
    List<Trade> findByOrderId(UUID orderId);
    Optional<Trade> findByOrderItemId(UUID orderItemId);

    @Query(value="select * from public_trades where card_variant_id=:variantId order by occurred_at desc, id desc", nativeQuery=true)
    List<Trade> findRecent(@Param("variantId") UUID variantId, Pageable pageable);

    @Query(value="""
            select * from public_trades where card_variant_id=:variantId
              and card_condition is not distinct from :condition
              and grading_company is not distinct from :company
              and grading_grade is not distinct from :grade
              and grading_label is not distinct from :label
            order by occurred_at desc,id desc
            """,nativeQuery=true)
    List<Trade> recentMatching(UUID variantId, String condition, String company, String grade, String label, Pageable pageable);

    @Query(value="select avg(price) from public_trades where card_variant_id=:variantId and occurred_at>=:since", nativeQuery=true)
    Double averageSince(@Param("variantId") UUID variantId, @Param("since") Instant since);

    @Query(value="select count(*) from public_trades where card_variant_id=:variantId and occurred_at>=:since", nativeQuery=true)
    long countSince(@Param("variantId") UUID variantId, @Param("since") Instant since);

    @Query(value = """
            select percentile_cont(0.5) within group (order by price)
              from public_trades
             where card_variant_id = :variantId
               and excluded = false
               and occurred_at >= :since
            """, nativeQuery = true)
    Number medianSince(@Param("variantId") UUID variantId, @Param("since") Instant since);
}
