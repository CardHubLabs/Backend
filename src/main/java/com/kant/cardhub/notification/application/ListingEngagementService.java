package com.kant.cardhub.notification.application;

import com.kant.cardhub.alert.application.PriceAlertService;
import com.kant.cardhub.notification.domain.NotificationType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class ListingEngagementService {

    private final JdbcTemplate jdbcTemplate;
    private final PriceAlertService priceAlertService;
    private final NotificationService notificationService;

    public ListingEngagementService(
            JdbcTemplate jdbcTemplate,
            PriceAlertService priceAlertService,
            NotificationService notificationService
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.priceAlertService = priceAlertService;
        this.notificationService = notificationService;
    }

    @Transactional
    public void resume(UUID seller) {
        var rows=jdbcTemplate.queryForList("""
            delete from paused_listing_events e using listings l where l.id=e.listing_id and l.seller_id=?
            returning l.id,l.card_variant_id,l.status,l.moderation_status,l.price,e.previous_price
            """,seller);
        for (var row:rows) {
            if (!"ACTIVE".equals(row.get("status")) || !"CLEAR".equals(row.get("moderation_status"))) continue;
            UUID listing=(UUID)row.get("id"), variant=(UUID)row.get("card_variant_id");
            long price=((Number)row.get("price")).longValue();
            var old=(Number)row.get("previous_price");
            if (old==null) onPublished(listing,variant,seller,price);
            else if (old.longValue()!=price) onPriceChanged(listing,variant,seller,old.longValue(),price);
        }
    }

    @Transactional
    public void onPublished(UUID listingId, UUID variantId, UUID sellerId, long price) {
        notifyVariantFollowers(listingId, variantId, sellerId);
        priceAlertService.evaluateVariant(variantId);
        notifyUndercutSellers(listingId, variantId, sellerId, price);
    }

    @Transactional
    public void onPriceChanged(
            UUID listingId,
            UUID variantId,
            UUID sellerId,
            long previousPrice,
            long currentPrice
    ) {
        priceAlertService.evaluateVariant(variantId);
        if (currentPrice < previousPrice) {
            notifyUndercutSellers(listingId, variantId, sellerId, currentPrice);
        }
    }

    private void notifyVariantFollowers(UUID listingId, UUID variantId, UUID sellerId) {
        List<UUID> recipients = jdbcTemplate.queryForList("""
                SELECT DISTINCT f.user_id
                  FROM favorites f
                 WHERE f.card_variant_id = ?
                   AND f.user_id <> ?
                """, UUID.class, variantId, sellerId);

        if (recipients.isEmpty()) return;
        String name=jdbcTemplate.queryForObject("""
            select coalesce(c.name_ko,v.source_name,c.name) from card_variants v join cards c on c.id=v.card_id where v.id=?
            """,String.class,variantId);
        for (UUID recipientId : recipients) {
            notificationService.send(new NotificationCommand(
                    recipientId,
                    NotificationType.LISTING_ALERT,
                    "관심 카드의 새 매물이 등록됐어요",
                    name+" · 새 매물을 확인해 보세요.",
                    "LISTING",
                    listingId,
                    "LISTING_ALERT:" + listingId + ":" + recipientId
            ));
        }
    }

    private void notifyUndercutSellers(UUID listingId, UUID variantId, UUID sellerId, long price) {
        List<UUID> recipients = jdbcTemplate.queryForList("""
                SELECT DISTINCT seller_id
                  FROM available_listings l
                 WHERE card_variant_id = ?
                   AND EXISTS (SELECT 1 FROM available_listings x WHERE x.id=?
                     AND (l.card_condition,l.grading_company,l.grading_grade,l.grading_label) IS NOT DISTINCT FROM
                         (x.card_condition,x.grading_company,x.grading_grade,x.grading_label))
                   AND status = 'ACTIVE'
                   AND moderation_status = 'CLEAR'
                   AND price > ?
                   AND id <> ?
                   AND seller_id <> ?
                """, UUID.class, variantId, listingId, price, listingId, sellerId);

        for (UUID recipientId : recipients) {
            notificationService.send(new NotificationCommand(
                    recipientId,
                    NotificationType.UNDERCUT,
                    "더 낮은 가격의 매물이 등록됐어요",
                    "같은 카드의 최저가가 변경되었습니다.",
                    "LISTING",
                    listingId,
                    "UNDERCUT:" + listingId + ":" + price + ":" + recipientId
            ));
        }
    }
}
