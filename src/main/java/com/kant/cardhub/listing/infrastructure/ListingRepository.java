package com.kant.cardhub.listing.infrastructure;

import com.kant.cardhub.listing.domain.Listing;
import com.kant.cardhub.listing.domain.ListingModerationStatus;
import com.kant.cardhub.listing.domain.ListingStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ListingRepository extends JpaRepository<Listing, UUID> {

    @Query("select u.shopPaused from User u where u.id=:seller")
    boolean paused(UUID seller);

    @Query(value="select 1 from pg_advisory_xact_lock(hashtextextended(:certificate,0))",nativeQuery=true)
    int lockCertificate(String certificate);

    String OPEN_CERT = """
        FROM listings l WHERE l.grading_company=:company AND l.grading_cert_number=:number AND l.id<>:excluded
         AND (l.status IN ('ACTIVE','RESERVED','HIDDEN') OR (l.status='SOLD' AND EXISTS (
             SELECT 1 FROM order_items i JOIN orders o ON o.id=i.order_id
             WHERE i.listing_id=l.id AND o.status NOT IN ('CONFIRMED','REFUNDED','CANCELED'))))
        """;
    @Query(value="SELECT EXISTS(SELECT 1 "+ OPEN_CERT +" AND l.seller_id=:seller)",nativeQuery=true)
    boolean certificateListed(String company, String number, UUID excluded, UUID seller);

    @org.springframework.data.jpa.repository.Modifying(flushAutomatically=true)
    @Query(value="INSERT INTO certificate_reviews(listing_id,other_listing_id) SELECT :excluded,l.id "
            + OPEN_CERT + " AND l.seller_id<>:seller ON CONFLICT DO NOTHING",nativeQuery=true)
    int flagOtherSellers(String company, String number, UUID excluded, UUID seller);

    interface SellerStats {
        String getNickname();
        Double getRating();
        long getReviewCount();
        long getSales();
    }

    @Query(value="""
        select u.nickname as nickname,
          (select avg(rating) from reviews where seller_id=u.id) as rating,
          (select count(*) from reviews where seller_id=u.id) as "reviewCount",
          (select count(*) from orders where seller_id=u.id and status='CONFIRMED') as sales
        from users u where u.id=:seller
        """,nativeQuery=true)
    SellerStats sellerStats(UUID seller);

    String PUBLIC_SEARCH = """
            from Listing l where l.status = :status
              and l.moderationStatus = :moderationStatus
              and exists (select u.id from User u where u.id=l.sellerId and not u.shopPaused and u.status=com.kant.cardhub.user.domain.UserStatus.ACTIVE)
              and (:cardVariantId is null or l.cardVariantId = :cardVariantId)
              and (:minPrice is null or l.price >= :minPrice)
              and (:maxPrice is null or l.price <= :maxPrice)
              and (:gradingCompany is null or l.grading.company = :gradingCompany)
              and (:grade is null or l.grading.grade = :grade)
              and (:freeShipping = false or l.shippingFee = 0)
              and (:photoOnly = false or exists (select i.id from ListingImage i where i.listingId = l.id))
              and (:tier is null or :tier = case
                  when l.grading.company is null then 'RAW'
                  when l.grading.company = 'PSA' and l.grading.grade = '10' then 'PSA_10'
                  when l.grading.company = 'PSA' and l.grading.grade = '9' then 'PSA_9'
                  when l.grading.company = 'PSA' and l.grading.grade = '8' then 'PSA_8'
                  when l.grading.company = 'BGS' and l.grading.grade in ('9.5', '10') then 'BGS_9_5_UP'
                  else 'GRADED_OTHER'
              end)
            """;

    @Query(value = """
            select l as listing,
                   (select u.nickname from User u where u.id = l.sellerId) as sellerNickname,
                   (select avg(r.rating) from Review r where r.sellerId = l.sellerId) as sellerRating,
                   (select count(r.id) from Review r where r.sellerId = l.sellerId) as sellerReviewCount,
                   (select count(o.id) from CommerceOrder o where o.sellerId=l.sellerId and o.status=com.kant.cardhub.order.domain.OrderStatus.CONFIRMED) as sellerConfirmedSales,
                   (select count(i.id) from ListingImage i where i.listingId = l.id) as photoCount
            """ + PUBLIC_SEARCH + """
            order by
              case when :sort = 'priceAsc' then l.price end asc,
              case when :sort = 'priceDesc' then l.price end desc,
              case when :sort in ('priceAsc', 'priceDesc') then l.id end asc,
              case when :sort = 'seller'
                  then (select avg(r.rating) from Review r where r.sellerId = l.sellerId) end desc nulls last,
              case when :sort = 'condition' and l.grading.company is not null then 0
                   when :sort = 'condition' then 1 end asc,
              case when :sort = 'condition' then case cast(l.cardCondition as String)
                  when 'MINT' then 0 when 'NEAR_MINT' then 1 when 'LIGHT_PLAYED' then 2
                  when 'MODERATELY_PLAYED' then 3 when 'HEAVILY_PLAYED' then 4 else 5 end end asc,
              case when :sort in ('total', 'condition', 'seller') then l.price + l.shippingFee end asc,
              l.createdAt desc, l.id desc
            """, countQuery = "select count(l) " + PUBLIC_SEARCH)
    Page<PublicListing> search(
            @Param("status") ListingStatus status,
            @Param("moderationStatus") ListingModerationStatus moderationStatus,
            @Param("cardVariantId") UUID cardVariantId,
            @Param("minPrice") Long minPrice,
            @Param("maxPrice") Long maxPrice,
            @Param("sort") String sort,
            @Param("tier") String tier,
            @Param("gradingCompany") String gradingCompany,
            @Param("grade") String grade,
            @Param("freeShipping") boolean freeShipping,
            @Param("photoOnly") boolean photoOnly,
            Pageable pageable
    );

    interface PublicListing {
        Listing getListing();
        String getSellerNickname();
        Double getSellerRating();
        long getSellerReviewCount();
        long getSellerConfirmedSales();
        long getPhotoCount();
    }

    Page<Listing> findAllBySellerIdAndStatusNot(UUID sellerId, ListingStatus excludedStatus, Pageable pageable);

    List<Listing> findAllByIdInOrderByIdAsc(List<UUID> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from Listing l where l.id = :id")
    Optional<Listing> findByIdForUpdate(@Param("id") UUID id);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Listing l
               set l.status = :reserved,
                   l.reservationOrderId = :orderId,
                   l.reservationExpiresAt = :expiresAt,
                   l.updatedAt = :now,
                   l.version = l.version + 1
             where l.id = :listingId
               and l.status = :active
               and l.moderationStatus = :clear
            """)
    int reserveIfActive(
            @Param("listingId") UUID listingId,
            @Param("orderId") UUID orderId,
            @Param("expiresAt") Instant expiresAt,
            @Param("now") Instant now,
            @Param("active") ListingStatus active,
            @Param("reserved") ListingStatus reserved,
            @Param("clear") ListingModerationStatus clear
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Listing l
               set l.status = case
                                  when l.moderationStatus = :blocked then :hidden
                                  else :active
                              end,
                   l.reservationOrderId = null,
                   l.reservationExpiresAt = null,
                   l.updatedAt = :now,
                   l.version = l.version + 1
             where l.id = :listingId and l.status = :reserved and l.reservationOrderId = :orderId
            """)
    int releaseIfReservedByOrder(
            @Param("listingId") UUID listingId,
            @Param("orderId") UUID orderId,
            @Param("now") Instant now,
            @Param("active") ListingStatus active,
            @Param("hidden") ListingStatus hidden,
            @Param("reserved") ListingStatus reserved,
            @Param("blocked") ListingModerationStatus blocked
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Listing l
               set l.status = :sold,
                   l.reservationOrderId = null,
                   l.reservationExpiresAt = null,
                   l.updatedAt = :now,
                   l.version = l.version + 1
             where l.id = :listingId and l.status = :reserved and l.reservationOrderId = :orderId
            """)
    int markSoldIfReservedByOrder(
            @Param("listingId") UUID listingId,
            @Param("orderId") UUID orderId,
            @Param("now") Instant now,
            @Param("reserved") ListingStatus reserved,
            @Param("sold") ListingStatus sold
    );
}
