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
        notifyBidders(listingId);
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
        notifyBidders(listingId);
        if (currentPrice < previousPrice) {
            notifyUndercutSellers(listingId, variantId, sellerId, currentPrice);
        }
    }

    private void notifyBidders(UUID listing) {
        var matches=jdbcTemplate.queryForList("""
            select distinct b.buyer_id from active_bids b join available_listings l on l.card_variant_id=b.variant_id
            where l.id=? and b.buyer_id<>l.seller_id and not members_blocked(b.buyer_id,l.seller_id) and l.price<=b.price and (
              (b.min_condition is not null and l.card_condition is not null and
                raw_condition_rank(l.card_condition)<=raw_condition_rank(b.min_condition))
              or (b.company is not null and (b.company,b.grade,b.label) is not distinct from
                   (l.grading_company,l.grading_grade,l.grading_label)))
            """,UUID.class,listing);
        for(UUID buyer:matches) notificationService.send(new NotificationCommand(buyer,NotificationType.LISTING_ALERT,
                "구매 희망가에 맞는 매물이 올라왔습니다.","배송비와 매물 상태를 확인한 뒤 직접 주문해 주세요.",
                "LISTING",listing,"bid:"+listing+":"+buyer));
    }

    private static String key(String type,UUID seller,UUID variant,UUID user) {
        return type+":"+seller+":"+variant+":"+user+":"+java.time.Instant.now().getEpochSecond()/3600;
    }

    private void notifyVariantFollowers(UUID listingId, UUID variantId, UUID sellerId) {
        List<UUID> recipients = jdbcTemplate.queryForList("""
                select distinct f.user_id from favorites f
                join card_variants a on a.id=f.card_variant_id join card_variants b on b.id=?
                where f.user_id<>? and not members_blocked(f.user_id,?) and (a.id=b.id and not exists(select 1 from favorite_languages where user_id=f.user_id)
                    or coalesce(a.english_variant_id,a.id)=coalesce(b.english_variant_id,b.id)
                    and exists(select 1 from favorite_languages where user_id=f.user_id and language=b.language))
                union select user_id from shop_follows where seller_id=?
                """, UUID.class, variantId, sellerId,sellerId,sellerId);

        if (recipients.isEmpty()) return;
        String name=jdbcTemplate.queryForObject("""
            select coalesce(c.name_ko,v.source_name,c.name) from card_variants v join cards c on c.id=v.card_id where v.id=?
            """,String.class,variantId);
        for (UUID recipientId : recipients) {
            notificationService.send(new NotificationCommand(
                    recipientId,
                    NotificationType.LISTING_ALERT,
                    "새 매물이 등록됐어요",
                    name+" · 새 매물을 확인해 보세요.",
                    "LISTING",
                    listingId,
                    key("LISTING_ALERT",sellerId,variantId,recipientId)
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
                   AND seller_id <> ? AND NOT members_blocked(seller_id,?)
                """, UUID.class, variantId, listingId, price, listingId, sellerId, sellerId);

        for (UUID recipientId : recipients) {
            notificationService.send(new NotificationCommand(
                    recipientId,
                    NotificationType.UNDERCUT,
                    "더 낮은 가격의 매물이 등록됐어요",
                    "같은 카드의 최저가가 변경되었습니다.",
                    "LISTING",
                    listingId,
                    key("UNDERCUT",sellerId,variantId,recipientId)
            ));
        }
    }
}
