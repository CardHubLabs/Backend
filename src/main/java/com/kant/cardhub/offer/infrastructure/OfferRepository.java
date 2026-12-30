package com.kant.cardhub.offer.infrastructure;

import com.kant.cardhub.offer.domain.Offer;
import com.kant.cardhub.offer.domain.OfferStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OfferRepository extends JpaRepository<Offer, UUID> {
    interface Outcome {
        UUID getBuyer();
        long getConfirmed();
        long getUnordered();
    }
    @Query(value="""
        select u.id as buyer,
          (select count(*) from orders o where o.buyer_id=u.id and status='CONFIRMED') as confirmed,
          (select count(*) from offers f where f.buyer_id=u.id and f.accepted_at is not null and f.status='EXPIRED'
            and f.expires_at<=f.updated_at and not exists(select 1 from order_items i where i.source_offer_id=f.id)) as unordered
        from users u where u.id in (:buyers)
        """,nativeQuery=true)
    List<Outcome> outcomes(Collection<UUID> buyers);

    @Query("select o.listingId from Offer o where o.id=:id")
    Optional<UUID> listingIdFor(@Param("id") UUID id);
    boolean existsByListingIdAndStatusInAndExpiresAtAfter(UUID listingId, Collection<OfferStatus> statuses, Instant now);
    boolean existsByListingIdAndBuyerIdAndStatusIn(UUID listingId, UUID buyerId, Collection<OfferStatus> statuses);
    Page<Offer> findAllByBuyerIdAndStatus(UUID buyerId, OfferStatus status, Pageable pageable);
    Page<Offer> findAllBySellerIdAndStatus(UUID sellerId, OfferStatus status, Pageable pageable);
    java.util.Optional<Offer> findFirstByListingIdAndBuyerIdAndStatusInAndExpiresAtAfterOrderByCreatedAtDesc(
        UUID listingId,UUID buyerId,Collection<OfferStatus> status,Instant now);
    Page<Offer> findAllByBuyerId(UUID buyerId, Pageable pageable);
    Page<Offer> findAllBySellerId(UUID sellerId, Pageable pageable);
    List<Offer> findAllByListingIdAndStatusIn(UUID listingId, Collection<OfferStatus> statuses);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Offer o where o.id = :id")
    Optional<Offer> findByIdForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select o from Offer o
             where o.listingId = :listingId and o.status in :statuses
             order by o.id
            """)
    List<Offer> findAllByListingIdAndStatusInForUpdate(
            @Param("listingId") UUID listingId,
            @Param("statuses") Collection<OfferStatus> statuses
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select o from Offer o
             where o.status in :statuses and o.expiresAt <= :now
               and not exists (select 1 from OrderItem i where i.reservedOfferId=o.id
                   and i.order.status=com.kant.cardhub.order.domain.OrderStatus.PAYMENT_PENDING)
             order by o.expiresAt asc, o.id asc
            """)
    List<Offer> findExpiredForUpdate(
            @Param("statuses") Collection<OfferStatus> statuses,
            @Param("now") Instant now,
            Pageable pageable
    );
}
