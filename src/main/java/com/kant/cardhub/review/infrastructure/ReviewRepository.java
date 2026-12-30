package com.kant.cardhub.review.infrastructure;

import com.kant.cardhub.review.domain.Review;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ReviewRepository extends JpaRepository<Review, UUID> {
    boolean existsByOrderId(UUID orderId);
    Optional<Review> findByOrderId(UUID orderId);
    @Query(value="select * from public_reviews where seller_id=:sellerId order by created_at desc,id",nativeQuery=true)
    List<Review> findBySellerIdOrderByCreatedAtDesc(UUID sellerId, Pageable pageable);

    @Query(value="select avg(rating) from public_reviews where seller_id=:sellerId",nativeQuery=true)
    Double averageRating(@Param("sellerId") UUID sellerId);

    @Query(value="select count(*) from public_reviews where seller_id=:sellerId",nativeQuery=true)
    long countBySellerId(UUID sellerId);
}
