package com.kant.cardhub.offer.application;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.listing.domain.Listing;
import com.kant.cardhub.listing.infrastructure.ListingRepository;
import com.kant.cardhub.offer.domain.Offer;
import com.kant.cardhub.offer.domain.OfferAction;
import com.kant.cardhub.offer.domain.OfferActionType;
import com.kant.cardhub.offer.domain.OfferDecision;
import com.kant.cardhub.offer.domain.OfferStatus;
import com.kant.cardhub.offer.infrastructure.OfferActionRepository;
import com.kant.cardhub.offer.infrastructure.OfferRepository;
import com.kant.cardhub.user.application.ActiveUserLock;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

@Service
@Transactional(readOnly = true)
public class OfferService {

    private static final Duration OFFER_TTL = Duration.ofHours(48);
    private static final EnumSet<OfferStatus> ACTIVE_FOR_BUYER = EnumSet.of(
            OfferStatus.PENDING, OfferStatus.COUNTERED, OfferStatus.ACCEPTED
    );
    private static final EnumSet<OfferStatus> EXPIRABLE = EnumSet.of(
            OfferStatus.PENDING, OfferStatus.COUNTERED, OfferStatus.ACCEPTED
    );

    private final OfferRepository offerRepository;
    private final OfferActionRepository actionRepository;
    private final ListingRepository listingRepository;
    private final Clock clock;
    private final com.kant.cardhub.catalog.application.CatalogService catalog;
    private final List<OfferEventPort> eventPorts;
    private final ActiveUserLock activeUserLock;
    private final com.kant.cardhub.user.application.TradeAccess access;

    public OfferService(
            com.kant.cardhub.user.application.TradeAccess access,
            OfferRepository offerRepository,
            OfferActionRepository actionRepository,
            ListingRepository listingRepository,
            Clock clock,
            List<OfferEventPort> eventPorts,
            ActiveUserLock activeUserLock,com.kant.cardhub.catalog.application.CatalogService catalog
    ) {
        this.access = access;
        this.offerRepository = offerRepository;
        this.actionRepository = actionRepository;
        this.listingRepository = listingRepository;
        this.clock = clock;
        this.catalog=catalog;
        this.eventPorts = List.copyOf(eventPorts);
        this.activeUserLock = activeUserLock;
    }

    @Transactional
    public OfferView.Detail create(UUID buyerId, UUID listingId, long offeredPrice) {
        activeUserLock.requireActive(buyerId);
        Listing listing = listingRepository.findByIdForUpdate(listingId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LISTING_NOT_FOUND));
        if (!listing.isReservable() || listingRepository.unavailable(listing.getId())) throw new BusinessException(ErrorCode.LISTING_INVALID_STATE);
        access.requireOpen(buyerId,listing.getSellerId());
        if (listing.isOwnedBy(buyerId)) throw new BusinessException(ErrorCode.OFFER_FORBIDDEN);
        if(!listing.isOffersEnabled()) throw new BusinessException(ErrorCode.LISTING_INVALID_STATE);
        if (offeredPrice < Math.max(Offer.MIN_PRICE,listing.getMinOfferPrice()) || offeredPrice > listing.getPrice()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "설정된 최소 제안가와 현재 매물 가격을 확인해 주세요.");
        }
        expireForListing(listingId, clock.instant());
        if (offerRepository.existsByListingIdAndBuyerIdAndStatusIn(listingId, buyerId, ACTIVE_FOR_BUYER)) {
            throw new BusinessException(ErrorCode.CONFLICT, "이 매물에 진행 중인 제안이 있습니다.");
        }
        Instant now = clock.instant();
        try {
            Offer draft=Offer.create(
                    listingId, buyerId, listing.getSellerId(), offeredPrice, now.plus(OFFER_TTL), now);
            draft.snapshotPrice(listing.getPrice());
            Offer offer=offerRepository.saveAndFlush(draft);
            actionRepository.save(OfferAction.create(
                    offer.getId(), buyerId, OfferActionType.CREATED, offeredPrice, now
            ));
            eventPorts.forEach(port -> port.onReply(listing.getSellerId(), offer.getId(),
                    OfferStatus.PENDING, "offer-created:" + offer.getId()));
            return toDetail(offer);
        } catch (DataIntegrityViolationException exception) {
            throw new BusinessException(ErrorCode.CONFLICT, "이 매물에 진행 중인 제안이 있습니다.");
        }
    }

    @Transactional
    public OfferView.Detail respond(
            UUID actorId,
            UUID offerId,
            OfferDecision decision,
            Long counterPrice
    ) {
        activeUserLock.requireActive(actorId);
        Listing lockedListing = null;
        Offer offer;
        if (decision == OfferDecision.ACCEPT || decision == OfferDecision.COUNTER) {
            UUID listingId = offerRepository.listingIdFor(offerId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.OFFER_NOT_FOUND));
            lockedListing = lockActiveListing(listingId);
            expireForListing(listingId, clock.instant());
            offer = locked(offerId);
            access.requireOpen(offer.getBuyerId(),offer.getSellerId());
        } else {
            offer = locked(offerId);
        }
        Instant now = clock.instant();
        OfferActionType actionType;
        Long actionPrice;

        switch (decision) {
            case ACCEPT -> {
                if(agreed(offer.getListingId())) throw new BusinessException(ErrorCode.CONFLICT);
                offer.accept(actorId, now);
                actionType = OfferActionType.ACCEPTED;
                actionPrice = offer.acceptedPrice();
            }
            case REJECT -> {
                offer.reject(actorId, now);
                actionType = OfferActionType.REJECTED;
                actionPrice = null;
            }
            case COUNTER -> {
                if (counterPrice == null) {
                    throw new BusinessException(ErrorCode.VALIDATION_ERROR, "역제안 가격이 필요합니다.");
                }
                offer.counter(actorId, counterPrice, lockedListing.getPrice(), now);
                actionType = OfferActionType.COUNTERED;
                actionPrice = counterPrice;
            }
            default -> throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }

        actionRepository.save(OfferAction.create(offer.getId(), actorId, actionType, actionPrice, now));
        UUID recipientId = actorId.equals(offer.getBuyerId()) ? offer.getSellerId() : offer.getBuyerId();
        eventPorts.forEach(port -> port.onReply(
                recipientId,
                offer.getId(),
                offer.getStatus(),
                "offer-reply:" + offer.getId() + ":" + offer.getVersion() + ":" + offer.getStatus()
        ));
        try {
            offerRepository.flush();
        } catch (DataIntegrityViolationException exception) {
            throw new BusinessException(ErrorCode.CONFLICT, "이미 수락된 다른 제안이 있습니다.");
        }
        return toDetail(offer);
    }

    public OfferView.WithHistory detail(UUID actorId, UUID offerId) {
        Offer offer = offerRepository.findById(offerId)
                .orElseThrow(() -> new BusinessException(ErrorCode.OFFER_NOT_FOUND));
        requireParticipant(offer, actorId);
        return new OfferView.WithHistory(
                toDetail(offer),
                actionRepository.findAllByOfferIdOrderByCreatedAtAsc(offerId).stream()
                        .map(action -> new OfferView.Action(
                                action.getActorId(), action.getActionType(), action.getPrice(), action.getCreatedAt()
                        )).toList()
        );
    }

    public OfferView.Page<OfferView.Detail> mine(UUID userId, OfferRole role, int page, int size) {
        return mine(userId,role,page,size,null);
    }

    public OfferView.Detail activeForBuyer(UUID listingId,UUID buyerId) {
        if (buyerId==null) return null;
        return offerRepository.findFirstByListingIdAndBuyerIdAndStatusInAndExpiresAtAfterOrderByCreatedAtDesc(
                listingId,buyerId,ACTIVE_FOR_BUYER,clock.instant()).map(OfferService::toDetail).orElse(null);
    }

    public OfferView.Page<OfferView.Detail> mine(UUID userId, OfferRole role,int page,int size,OfferStatus status) {
        var pageable = PageRequest.of(page,size,Sort.by(Sort.Direction.DESC,"createdAt","id"));
        var result = role == OfferRole.SELLER
                ? (status==null?offerRepository.findAllBySellerId(userId,pageable):offerRepository.findAllBySellerIdAndStatus(userId,status,pageable))
                : (status==null?offerRepository.findAllByBuyerId(userId,pageable):offerRepository.findAllByBuyerIdAndStatus(userId,status,pageable));
        var variants=new java.util.HashMap<UUID,UUID>();
        listingRepository.findAllById(result.getContent().stream().map(Offer::getListingId).distinct().toList())
                .forEach(l->variants.put(l.getId(),l.getCardVariantId()));
        var cards=catalog.cardsForVariants(variants.values());
        var outcomes=new java.util.HashMap<UUID,OfferRepository.Outcome>();
        if(role==OfferRole.SELLER && !result.isEmpty())
            offerRepository.outcomes(result.stream().map(Offer::getBuyerId).distinct().toList())
                .forEach(r->outcomes.put(r.getBuyer(),r));
        return new OfferView.Page<>(
                result.getContent().stream().map(o->toDetail(o,cards.get(variants.get(o.getListingId())),outcomes.get(o.getBuyerId()))).toList(),
                result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages()
        );
    }

    @Transactional
    public long quote(UUID offerId, UUID buyerId, UUID listingId) {
        return locked(offerId).quote(buyerId, listingId, clock.instant());
    }

    // Called under the same listing lock as the payment transition.
    @Transactional
    public void closeSold(UUID listingId, UUID selected, Instant now) {
        if (selected != null) {
            Offer winner = locked(selected);
            if (!winner.getListingId().equals(listingId)) throw new BusinessException(ErrorCode.OFFER_INVALID_STATE);
            if (winner.getStatus() != OfferStatus.CONSUMED) {
                winner.settleReservation(now);
                actionRepository.save(OfferAction.create(selected, winner.getBuyerId(),
                        OfferActionType.CONSUMED, winner.acceptedPrice(), now));
                offerRepository.flush();
            }
        }
        for (Offer other : offerRepository.findAllByListingIdAndStatusInForUpdate(listingId, EXPIRABLE)) {
            if (other.expireForListingBlock(now)) {
                actionRepository.save(OfferAction.create(other.getId(),null,OfferActionType.EXPIRED,null,now));
                eventPorts.forEach(port -> port.onExpired(other.getBuyerId(),other.getId(),"offer-expired:sold:"+other.getId()));
            }
        }
    }

    private void expireForListing(UUID listingId, Instant now) {
        for (Offer offer : offerRepository.findAllByListingIdAndStatusInForUpdate(listingId, EXPIRABLE)) {
            if (offer.expire(now)) recordExpiry(offer, now);
        }
        offerRepository.flush();
    }

    private void recordExpiry(Offer offer, Instant now) {
        actionRepository.save(OfferAction.create(offer.getId(), null, OfferActionType.EXPIRED, null, now));
        for(UUID recipient:List.of(offer.getBuyerId(),offer.getSellerId()))
            eventPorts.forEach(port -> port.onExpired(recipient,offer.getId(),"offer-expired:"+offer.getId()+":"+recipient));
    }

    @Transactional
    public int expireDueOffers(int requestedLimit) {
        int limit = Math.max(1, Math.min(requestedLimit, 500));
        Instant now = clock.instant();
        List<Offer> offers = offerRepository.findExpiredForUpdate(
                EXPIRABLE, now, PageRequest.of(0, limit)
        );
        int expired = 0;
        for (Offer offer : offers) {
            if (offer.expire(now)) {
                expired++;
                recordExpiry(offer, now);
            }
        }
        return expired;
    }

    @Transactional
    public int expireForBlockedListing(UUID listingId, UUID adminId) {
        Instant now = clock.instant();
        List<Offer> offers = offerRepository.findAllByListingIdAndStatusInForUpdate(listingId, EXPIRABLE);
        int expired = 0;
        for (Offer offer : offers) {
            if (offer.expireForListingBlock(now)) {
                expired++;
                actionRepository.save(OfferAction.create(
                        offer.getId(), adminId, OfferActionType.EXPIRED, null, now
                ));
                eventPorts.forEach(port -> port.onExpired(
                        offer.getBuyerId(), offer.getId(), "offer-expired:listing-block:" + offer.getId()
                ));
            }
        }
        return expired;
    }

    public boolean hasCommitment(UUID listingId) {
        return offerRepository.existsByListingIdAndStatusInAndExpiresAtAfter(
                listingId, List.of(OfferStatus.COUNTERED, OfferStatus.ACCEPTED), clock.instant());
    }

    private Offer locked(UUID offerId) {
        return offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> new BusinessException(ErrorCode.OFFER_NOT_FOUND));
    }

    private Listing lockActiveListing(UUID listingId) {
        Listing listing = listingRepository.findByIdForUpdate(listingId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LISTING_NOT_FOUND));
        if (!listing.isReservable() || listingRepository.unavailable(listing.getId())) throw new BusinessException(ErrorCode.LISTING_INVALID_STATE);
        return listing;
    }

    public boolean agreed(UUID listingId) {
        return offerRepository.existsByListingIdAndStatusInAndExpiresAtAfter(listingId,List.of(OfferStatus.ACCEPTED),clock.instant());
    }

    private static void requireParticipant(Offer offer, UUID actorId) {
        if (!offer.getBuyerId().equals(actorId) && !offer.getSellerId().equals(actorId)) {
            throw new BusinessException(ErrorCode.OFFER_FORBIDDEN);
        }
    }

    private static OfferView.Detail toDetail(Offer offer) { return toDetail(offer,null,null); }

    private static OfferView.Detail toDetail(Offer offer,com.kant.cardhub.catalog.application.CatalogView.VariantCard card,OfferRepository.Outcome outcome) {
        Long acceptedPrice = offer.getStatus() == OfferStatus.ACCEPTED || offer.getStatus() == OfferStatus.CONSUMED
                ? offer.acceptedPrice() : null;
        return new OfferView.Detail(
                offer.getId(), offer.getListingId(), offer.getBuyerId(), offer.getSellerId(),
                offer.getOfferedPrice(), offer.getCounterPrice(), acceptedPrice, offer.getStatus(),
                offer.getExpiresAt(), offer.getCreatedAt(), offer.getUpdatedAt(),card,outcome==null?null:outcome.getConfirmed(),outcome==null?null:outcome.getUnordered()
        );
    }
}
