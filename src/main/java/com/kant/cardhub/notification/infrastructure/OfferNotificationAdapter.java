package com.kant.cardhub.notification.infrastructure;

import com.kant.cardhub.notification.application.NotificationCommand;
import com.kant.cardhub.notification.application.NotificationService;
import com.kant.cardhub.notification.domain.NotificationType;
import com.kant.cardhub.offer.application.OfferEventPort;
import com.kant.cardhub.offer.domain.OfferStatus;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class OfferNotificationAdapter implements OfferEventPort {

    private final NotificationService notificationService;

    private final com.kant.cardhub.offer.infrastructure.OfferRepository offers;
    private final org.springframework.jdbc.core.JdbcTemplate db;

    public OfferNotificationAdapter(NotificationService notificationService,
            com.kant.cardhub.offer.infrastructure.OfferRepository offers,org.springframework.jdbc.core.JdbcTemplate db) {
        this.offers=offers;
        this.db=db;
        this.notificationService = notificationService;
    }

    @Override
    public void onReply(UUID recipientId, UUID offerId, OfferStatus status, String dedupeKey) {
        notificationService.send(new NotificationCommand(
                recipientId,
                status == OfferStatus.PENDING ? NotificationType.OFFER_RECEIVED : NotificationType.OFFER_REPLY,
                title(status),
                describe(offerId,recipientId,status),
                "OFFER",
                offerId,
                dedupeKey
        ));
    }

    @Override
    public void onExpired(UUID recipientId, UUID offerId, String dedupeKey) {
        var offer=offers.findById(offerId).orElseThrow();
        String reason=dedupeKey.startsWith("offer-expired:sold:")?"다른 구매자가 먼저 결제했습니다.":
                dedupeKey.startsWith("offer-expired:listing-block:")?"매물 판매가 중단됐습니다.":
                offer.getAcceptedAt()!=null?"합의한 가격으로 주문할 기한이 지났습니다.":
                "제안에 답할 기한이 지났습니다.";
        notificationService.send(new NotificationCommand(
                recipientId,
                NotificationType.OFFER_EXPIRED,
                "가격 제안이 만료됐어요",
                describe(offerId,recipientId,OfferStatus.EXPIRED).replace(message(OfferStatus.EXPIRED),reason),
                "OFFER",
                offerId,
                dedupeKey
        ));
    }

    private String describe(UUID id,UUID recipient,OfferStatus status) {
        var offer=offers.findById(id).orElseThrow();
        var card=db.queryForObject("""
                select left(coalesce(c.name_ko,c.name),100) from listings l
                join card_variants v on v.id=l.card_variant_id join cards c on c.id=v.card_id where l.id=?
                """,String.class,offer.getListingId());
        long amount=offer.getCounterPrice()==null ? offer.getOfferedPrice() : offer.getCounterPrice();
        String text=status==OfferStatus.ACCEPTED && recipient.equals(offer.getSellerId())
                ? "구매자가 역제안을 수락했습니다. 결제 완료 후 발송해 주세요." : message(status);
        String deadline=switch (status) {
            case ACCEPTED,COUNTERED,PENDING -> " 유효 기한 "+java.time.format.DateTimeFormatter.ofPattern("MM/dd HH:mm")
                    .withZone(java.time.ZoneId.of("Asia/Seoul")).format(offer.getExpiresAt())+" (한국 시간)";
            default -> "";
        };
        return card+" · "+String.format(java.util.Locale.KOREA,"%,d원",amount)+" · "+text+deadline;
    }

    private String title(OfferStatus status) {
        return switch (status) {
            case ACCEPTED -> "가격 제안이 수락됐어요";
            case REJECTED -> "가격 제안이 거절됐어요";
            case COUNTERED -> "새로운 역제안이 도착했어요";
            case EXPIRED -> "가격 제안이 만료됐어요";
            case CONSUMED -> "가격 제안으로 주문이 생성됐어요";
            case PENDING -> "새 가격 제안이 도착했어요";
        };
    }

    private String message(OfferStatus status) {
        return switch (status) {
            case ACCEPTED -> "합의 기한 안에 주문해 주세요. 주문 전에는 다른 사람이 구매할 수 있습니다.";
            case REJECTED -> "상대방이 가격 제안을 거절했습니다.";
            case COUNTERED -> "상대방이 새로운 가격을 제안했습니다.";
            case EXPIRED -> "기한 만료 또는 판매 상태 변경으로 가격 제안이 종료되었습니다.";
            case CONSUMED -> "수락된 가격 제안이 주문에 사용되었습니다.";
            case PENDING -> "판매 내역에서 제안을 확인하고 답변해 주세요.";
        };
    }
}
