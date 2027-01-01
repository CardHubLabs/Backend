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
    @Query(value="select members_blocked(:viewer,:seller)",nativeQuery=true)
    boolean blockedMembers(UUID viewer, UUID seller);

    @Query(value="select exists(select from withdrawal_requests where user_id=:user)",nativeQuery=true)
    boolean withdrawing(UUID user);

    @Query("select l.sellerId from Listing l where l.id=:id")
    Optional<UUID> sellerOf(UUID id);

    @Query("select u.shopPaused from User u where u.id=:seller")
    boolean paused(UUID seller);

    @Query(value="select not exists(select 1 from available_listings where id=:id)",nativeQuery=true)
    boolean unavailable(UUID id);

    @Query(value="select id from listings where id in (:ids) and id not in (select id from available_listings)",nativeQuery=true)
    java.util.Set<UUID> unavailableIds(java.util.Collection<UUID> ids);

    @org.springframework.data.jpa.repository.Modifying(flushAutomatically=true)
    @Query(value="""
        insert into paused_listing_events(listing_id,previous_price) values(:id,:previous)
        on conflict(listing_id) do update set previous_price=case
            when excluded.previous_price is null then null else paused_listing_events.previous_price end
        """,nativeQuery=true)
    int deferNotification(UUID id,Long previous);

    @Query(value="select 1 from pg_advisory_xact_lock(hashtextextended(:certificate,0))",nativeQuery=true)
    int lockCertificate(String certificate);

    String OPEN_CERT = """
        FROM listings l WHERE l.grading_company=:company AND l.grading_cert_number=:number AND l.id<>:excluded
         AND (l.status IN ('ACTIVE','RESERVED','HIDDEN') OR (l.status='SOLD' AND EXISTS (
             SELECT 1 FROM order_items i JOIN orders o ON o.id=i.order_id
             WHERE i.listing_id=l.id AND o.status NOT IN ('CONFIRMED','REFUNDED','CANCELLED'))))
        """;
    @Query(value="SELECT EXISTS(SELECT 1 "+ OPEN_CERT +" AND l.seller_id=:seller)",nativeQuery=true)
    boolean certificateListed(String company, String number, UUID excluded, UUID seller);

    @org.springframework.data.jpa.repository.Modifying(flushAutomatically=true)
    @Query(value="INSERT INTO certificate_reviews(listing_id,other_listing_id) SELECT :excluded,l.id "
            + OPEN_CERT + " AND l.seller_id<>:seller ON CONFLICT DO NOTHING",nativeQuery=true)
    int flagOtherSellers(String company, String number, UUID excluded, UUID seller);

    interface ReviewerTotal { UUID getSellerId(); long getReviewers(); }
    @Query(value="""
        select seller_id as "sellerId",count(distinct buyer_id) as reviewers from public_reviews
        where seller_id in (:sellers) group by seller_id
        """,nativeQuery=true)
    List<ReviewerTotal> reviewers(java.util.Collection<UUID> sellers);

    interface SellerStats {
        String getNickname();
        Double getRating();
        long getReviewCount();
        long getReviewerCount();
        long getSales();
    }

    @Query(value="""
        select u.nickname as nickname,
          (select avg(rating) from public_reviews where seller_id=u.id) as rating,
          (select count(*) from public_reviews where seller_id=u.id) as "reviewCount",
          (select count(distinct buyer_id) from public_reviews where seller_id=u.id) as "reviewerCount",
          (select count(*) from orders where seller_id=u.id and status='CONFIRMED') as sales
        from users u where u.id=:seller
        """,nativeQuery=true)
    SellerStats sellerStats(UUID seller);

    String PUBLIC_SEARCH = """
            from Listing l where l.status = :status
              and l.moderationStatus = :moderationStatus
              and exists (select a.id from AvailableListing a where a.id=l.id)
              and (:cardVariantId is null or l.cardVariantId = :cardVariantId)
              and (:minPrice is null or l.price >= :minPrice)
              and (:maxPrice is null or l.price <= :maxPrice)
              and (:gradingCompany is null or l.grading.company = :gradingCompany)
              and (:grade is null or l.grading.grade = :grade)
              and (:freeShipping = false or l.shippingFee = 0)
              and (:photoOnly = false or exists (select i.id from ListingImage i where i.listingId = l.id))
              and (:conditionRank<0 or case cast(l.cardCondition as String)
                  when 'MINT' then 0 when 'NEAR_MINT' then 1 when 'LIGHT_PLAYED' then 2
                  when 'MODERATELY_PLAYED' then 3 when 'HEAVILY_PLAYED' then 4 else 5 end <= :conditionRank)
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
                   (select avg(r.rating) from Review r where r.sellerId = l.sellerId and r.hiddenAt is null
                       and exists (select z.id from CommerceOrder z where z.id=r.orderId and z.status=com.kant.cardhub.order.domain.OrderStatus.CONFIRMED)) as sellerRating,
                   (select count(r.id) from Review r where r.sellerId = l.sellerId and r.hiddenAt is null
                       and exists (select z.id from CommerceOrder z where z.id=r.orderId and z.status=com.kant.cardhub.order.domain.OrderStatus.CONFIRMED)) as sellerReviewCount,
                   (select count(distinct r.buyerId) from Review r where r.sellerId = l.sellerId and r.hiddenAt is null
                       and exists (select z.id from CommerceOrder z where z.id=r.orderId and z.status=com.kant.cardhub.order.domain.OrderStatus.CONFIRMED)) as reviewerCount,
                   (select count(o.id) from CommerceOrder o where o.sellerId=l.sellerId and o.status=com.kant.cardhub.order.domain.OrderStatus.CONFIRMED) as sellerConfirmedSales,
                   (select count(i.id) from ListingImage i where i.listingId = l.id) as photoCount
            """ + PUBLIC_SEARCH + """
            order by
              case when :sort = 'priceAsc' then l.price end asc,
              case when :sort = 'priceDesc' then l.price end desc,
              case when :sort in ('priceAsc', 'priceDesc') then l.id end asc,
              case when :sort = 'seller'
                  then (select avg(r.rating) from Review r where r.sellerId = l.sellerId and r.hiddenAt is null
                       and exists (select z.id from CommerceOrder z where z.id=r.orderId and z.status=com.kant.cardhub.order.domain.OrderStatus.CONFIRMED)) end desc nulls last,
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
            @Param("conditionRank") int conditionRank,
            Pageable pageable
    );

    interface PublicListing {
        Listing getListing();
        String getSellerNickname();
        Double getSellerRating();
        long getSellerReviewCount();
        long getReviewerCount();
        long getSellerConfirmedSales();
        long getPhotoCount();
    }

    interface SellerListing {
        UUID getId();
        long getPendingOfferCount();
        Long getMedian30d();
        long getVolume30d();
    }

    String OWN_FILTER = """
        from listings l join card_variants v on v.id=l.card_variant_id
        join cards c on c.id=v.card_id join card_sets s on s.id=c.card_set_id
        where l.seller_id=:seller and l.status<>'DELETED'
          and (:state='' or :state=case when l.moderation_status='BLOCKED' then 'BLOCKED' else l.status end)
          and (:q='' or cardhub_matches(:q,concat_ws(' ',c.name,c.name_ko,c.name_en,c.name_ja,
                  c.card_number,s.name,l.grading_company,l.grading_grade,l.grading_cert_number)))
        """;

    @Query(value = """
        with own as (select l.*
        """+OWN_FILTER+"""
        )
        select l.id, o.pending as "pendingOfferCount", p.median as "median30d", p.volume as "volume30d"
        from own l
        cross join lateral (
            select count(*) as pending from offers f where f.listing_id=l.id
                and f.status='PENDING' and f.expires_at>now()
        ) o
        cross join lateral (
            select round(cast(percentile_cont(0.5) within group (order by t.price) as numeric)) as median,
                   count(*) as volume from public_trades t where t.card_variant_id=l.card_variant_id
              and t.occurred_at between now()-interval '30 days' and now()
              and t.card_condition is not distinct from l.card_condition
              and t.grading_company is not distinct from l.grading_company
              and t.grading_grade is not distinct from l.grading_grade
              and t.grading_label is not distinct from l.grading_label
        ) p
        order by case when :sort='gap' then abs(l.price-p.median) end desc nulls last,
                 case when :sort='offers' then o.pending end desc,
                 case when :sort='price-desc' then l.price end desc,
                 case when :sort='price-asc' then l.price end,
                 l.created_at desc,l.id
        """,countQuery="select count(*) "+OWN_FILTER,nativeQuery=true)
    Page<SellerListing> myListings(UUID seller,String state,String q,String sort,Pageable pageable);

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
