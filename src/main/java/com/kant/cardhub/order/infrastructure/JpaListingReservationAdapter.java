package com.kant.cardhub.order.infrastructure;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.order.application.port.ListingReservationPort;
import com.kant.cardhub.order.application.port.ListingSnapshot;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Repository
public class JpaListingReservationAdapter implements ListingReservationPort {

    private final com.kant.cardhub.offer.application.OfferService offers;

    private final java.time.Clock clock;

    public JpaListingReservationAdapter(com.kant.cardhub.offer.application.OfferService offers, java.time.Clock clock) {
        this.clock = clock;
        this.offers = offers;
    }

    @PersistenceContext
    private EntityManager entityManager;

    @Override
    public List<ListingSnapshot> lockAvailable(UUID buyerId, List<UUID> listingIds) {
        if (listingIds.isEmpty()) {
            return List.of();
        }
        List<?> sellerRows = entityManager.createNativeQuery("""
                        select distinct seller_id
                          from listings
                         where id in (:listingIds)
                        """)
                .setParameter("listingIds", listingIds)
                .getResultList();
        List<UUID> sellerIds = sellerRows.stream()
                .map(value -> value instanceof UUID uuid ? uuid : UUID.fromString(String.valueOf(value)))
                .toList();
        if (sellerIds.size() > 1) {
            throw new BusinessException(ErrorCode.MIXED_SELLER_ORDER);
        }
        if (sellerIds.size() == 1) {
            List<UUID> participantIds = java.util.stream.Stream.of(buyerId, sellerIds.getFirst())
                    .distinct()
                    .sorted()
                    .toList();
            @SuppressWarnings("unchecked")
            List<Object[]> participantRows = entityManager.createNativeQuery("""
                            select id, status, shop_paused
                              from users
                             where id in (:participantIds)
                             order by id
                             for no key update
                            """)
                    .setParameter("participantIds", participantIds)
                    .getResultList();
            if (participantRows.stream().anyMatch(row -> row[0].equals(sellerIds.getFirst()) && Boolean.TRUE.equals(row[2])))
                throw new BusinessException(ErrorCode.LISTING_INVALID_STATE, "휴무 중인 상점입니다.");
            if (participantRows.size() != participantIds.size()
                    || participantRows.stream().anyMatch(row -> !"ACTIVE".equals(String.valueOf(row[1])))) {
                throw new BusinessException(
                        ErrorCode.LISTING_INVALID_STATE,
                        "구매자 또는 판매자가 현재 거래 가능한 상태가 아닙니다."
                );
            }
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        select l.id, l.seller_id, l.card_variant_id,
                               left(coalesce(c.name_ko,cv.source_name,c.name),200), l.price, l.shipping_fee, l.status,
                               l.card_condition,
                               (select li.storage_key
                                  from listing_images li
                                 where li.listing_id = l.id
                                 order by li.sort_order, li.id
                                 limit 1) as primary_image_storage_key,
                               l.moderation_status, l.grading_company, l.grading_grade, l.grading_label, l.grading_cert_number,
                               cv.language, case when cv.language='EN' then cv.id else cv.english_variant_id end
                          from listings l
                          join card_variants cv on cv.id = l.card_variant_id
                          join cards c on c.id = cv.card_id
                         where l.id in (:listingIds)
                         order by l.id
                         for update of l
                        """)
                .setParameter("listingIds", listingIds)
                .getResultList();

        Map<UUID, ListingSnapshot> byId = new HashMap<>();
        for (Object[] row : rows) {
            UUID id = (UUID) row[0];
            String status = String.valueOf(row[6]);
            String moderationStatus = String.valueOf(row[9]);
            if ("RESERVED".equals(status)) throw new BusinessException(ErrorCode.LISTING_ALREADY_RESERVED);
            if (!"ACTIVE".equals(status) || !"CLEAR".equals(moderationStatus)) {
                throw new BusinessException(ErrorCode.LISTING_INVALID_STATE);
            }
            byId.put(id, new ListingSnapshot(
                    id,
                    (UUID) row[1],
                    (UUID) row[2],
                    String.valueOf(row[3]),
                    ((Number) row[4]).longValue(),
                    ((Number) row[5]).longValue(),
                    row[7] == null ? null : String.valueOf(row[7]),
                    row[8] == null ? null : String.valueOf(row[8]),
                    row[10] == null ? null : new com.kant.cardhub.listing.domain.Grading((String) row[10], (String) row[11], (String) row[12], (String) row[13]),
                    (String) row[14], (UUID) row[15]
            ));
        }
        if (byId.size() != listingIds.size()) {
            throw new BusinessException(ErrorCode.LISTING_NOT_FOUND);
        }
        // Re-read eligibility once the listing locks are held, including after waiting on a concurrent checkout.
        Number eligible = (Number) entityManager.createNativeQuery(
                        "select count(*) from available_listings where id in (:listingIds)")
                .setParameter("listingIds", listingIds).getSingleResult();
        if (eligible.intValue()!=listingIds.size()) {
            throw new BusinessException(ErrorCode.SELLER_NOT_READY);
        }
        List<ListingSnapshot> ordered = new ArrayList<>(listingIds.size());
        listingIds.forEach(id -> ordered.add(byId.get(id)));
        return ordered;
    }

    @Override
    public void reserveAll(List<UUID> listingIds, UUID orderId, Instant expiresAt) {
        int updated = entityManager.createNativeQuery("""
                        update listings
                           set status = 'RESERVED', reservation_order_id = :orderId,
                               reservation_expires_at = :expiresAt, version = version + 1
                         where id in (:listingIds) and status = 'ACTIVE'
                           and moderation_status = 'CLEAR'
                        """)
                .setParameter("orderId", orderId)
                .setParameter("expiresAt", expiresAt)
                .setParameter("listingIds", listingIds)
                .executeUpdate();
        if (updated != listingIds.size()) {
            throw new IllegalStateException("Failed to reserve every listing");
        }
    }

    @Override
    public void releaseOwned(List<UUID> listingIds, UUID orderId) {
        entityManager.createNativeQuery("""
                        update listings
                           set status = CASE WHEN id IN (select id from eligible_listings) THEN 'ACTIVE' ELSE 'HIDDEN' END,
                               reservation_order_id = null,
                               reservation_expires_at = null, version = version + 1
                         where id in (:listingIds) and status = 'RESERVED'
                           and reservation_order_id = :orderId
                        """)
                .setParameter("listingIds", listingIds)
                .setParameter("orderId", orderId)
                .executeUpdate();
    }

    @Override
    public void markSold(List<UUID> listingIds, UUID orderId) {
        int updated = entityManager.createNativeQuery("""
                        update listings
                           set status = 'SOLD', reservation_order_id = null,
                               reservation_expires_at = null, version = version + 1
                         where id in (:listingIds) and status = 'RESERVED'
                           and reservation_order_id = :orderId
                        """)
                .setParameter("listingIds", listingIds)
                .setParameter("orderId", orderId)
                .executeUpdate();
        if (updated != listingIds.size()) {
            throw new IllegalStateException("Listing reservation ownership changed before payment finalization");
        }
        var order = entityManager.find(com.kant.cardhub.order.domain.Order.class, orderId);
        order.getItems().forEach(item -> offers.closeSold(item.getListingId(), item.getSourceOfferId(), clock.instant()));
    }

    @Override
    public void hideSold(List<UUID> listingIds) {
        entityManager.createNativeQuery("""
                update listings set status='HIDDEN', version=version+1, updated_at=current_timestamp
                where id in (:listingIds) and status='SOLD'
                """).setParameter("listingIds", listingIds).executeUpdate();
    }

    @Override
    public void reactivateSold(List<UUID> listingIds) {
        entityManager.createNativeQuery("""
                        update listings
                           set status = CASE WHEN id IN (select id from eligible_listings) THEN 'ACTIVE' ELSE 'HIDDEN' END,
                               reservation_order_id = null,
                               reservation_expires_at = null, version = version + 1
                         where id in (:listingIds) and status = 'SOLD'
                        """)
                .setParameter("listingIds", listingIds)
                .executeUpdate();
    }
}
