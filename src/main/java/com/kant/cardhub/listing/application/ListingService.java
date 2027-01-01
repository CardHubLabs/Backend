package com.kant.cardhub.listing.application;

import com.kant.cardhub.operations.SellerService;
import com.kant.cardhub.offer.application.OfferService;
import java.util.Objects;
import com.kant.cardhub.catalog.application.CatalogService;
import com.kant.cardhub.catalog.application.CatalogView;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.listing.domain.CardCondition;
import com.kant.cardhub.listing.domain.Listing;
import com.kant.cardhub.listing.domain.ListingImage;
import com.kant.cardhub.listing.domain.ListingModerationStatus;
import com.kant.cardhub.listing.domain.ListingStatus;
import com.kant.cardhub.listing.infrastructure.ListingImageRepository;
import com.kant.cardhub.listing.infrastructure.ListingRepository;
import com.kant.cardhub.storage.application.ObjectStoragePort;
import com.kant.cardhub.storage.application.UploadService;
import com.kant.cardhub.storage.application.UploadView;
import com.kant.cardhub.user.application.ActiveUserLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@Transactional(readOnly = true)
public class ListingService {

    private final ListingRepository listingRepository;
    private final ListingImageRepository imageRepository;
    private final CatalogService catalogService;
    private final UploadService uploadService;
    private final ObjectStoragePort objectStorage;
    private final Clock clock;
    private final List<ListingEventPort> eventPorts;
    private final ActiveUserLock activeUserLock;
    private final SellerService sellers;
    private final OfferService offers;
    private final com.kant.cardhub.operations.CertificateService certificates;
    @Value("${CARDHUB_LISTING_PUBLICATION_ENABLED:true}")
    private boolean publicationEnabled = true;

    public ListingService(
            ListingRepository listingRepository,
            ListingImageRepository imageRepository,
            CatalogService catalogService,
            UploadService uploadService,
            ObjectStoragePort objectStorage,
            Clock clock,
            List<ListingEventPort> eventPorts,
            ActiveUserLock activeUserLock,
            SellerService sellers,
            OfferService offers,
            com.kant.cardhub.operations.CertificateService certificates
    ) {
        this.listingRepository = listingRepository;
        this.imageRepository = imageRepository;
        this.catalogService = catalogService;
        this.uploadService = uploadService;
        this.objectStorage = objectStorage;
        this.clock = clock;
        this.eventPorts = List.copyOf(eventPorts);
        this.activeUserLock = activeUserLock;
        this.sellers = sellers;
        this.offers = offers;
        this.certificates = certificates;
    }

    public ListingView.Page<ListingView.Summary> search(
            UUID cardVariantId,
            Long minPrice,
            Long maxPrice,
            String sort,
            String tier,
            String gradingCompany,
            String grade,
            boolean freeShipping,
            boolean photoOnly,
            int page,
            int size, CardCondition condition
    ) {
        if (condition!=null && (gradingCompany!=null || grade!=null || (tier!=null && !"RAW".equals(tier))))
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,"미감정 상태와 감정 등급은 함께 지정할 수 없습니다.");
        if (sort!=null && !List.of("latest","total","priceAsc","priceDesc","condition","seller").contains(sort))
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,"지원하지 않는 정렬입니다.");
        validateRange(minPrice, maxPrice);
        var result = listingRepository.search(
                ListingStatus.ACTIVE,
                ListingModerationStatus.CLEAR,
                cardVariantId,
                minPrice,
                maxPrice,
                sort,
                tier,
                gradingCompany,
                grade,
                freeShipping,
                photoOnly,condition==null?-1:condition.ordinal(),
                PageRequest.of(page, size)
        );
        var rows = result.getContent();
        var listings = rows.stream().map(ListingRepository.PublicListing::getListing).toList();
        var images = primaryImages(listings);
        var cards = catalogService.cardsForVariants(listings.stream().map(Listing::getCardVariantId).distinct().toList());
        var items = rows.stream().map(row -> {
            Listing listing = row.getListing();
            return toSummary(listing, images.get(listing.getId()), cards.get(listing.getCardVariantId()), row,null);
        }).toList();
        return new ListingView.Page<>(
                items, result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages()
        );
    }

    public ListingView.Detail detail(UUID listingId) { return detail(listingId,null); }

    public ListingView.Detail detail(UUID listingId, UUID viewer) {
        Listing listing = find(listingId);
        if ((viewer!=null && listingRepository.blockedMembers(viewer,listing.getSellerId()))
                || listing.isBlocked()
                || (listing.getStatus()==ListingStatus.ACTIVE && listingRepository.unavailable(listing.getId()))
                || listing.getStatus() == ListingStatus.DELETED
                || listing.getStatus() == ListingStatus.HIDDEN) {
            throw new BusinessException(ErrorCode.LISTING_NOT_FOUND);
        }
        return toDetail(listing,imageRepository.findAllByListingIdOrderBySortOrderAsc(listingId),viewer);
    }

    public ListingView.Page<ListingView.Summary> mine(UUID sellerId,
            com.kant.cardhub.listing.domain.ListingEffectiveStatus status,String q,String sort,int page,int size) {
        if (!List.of("recent","gap","offers","price-desc","price-asc").contains(sort))
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        var result=listingRepository.myListings(sellerId,status==null?"":status.name(),q.trim(),sort,PageRequest.of(page,size));
        var ids=result.stream().map(ListingRepository.SellerListing::getId).toList();
        var byId=listingRepository.findAllById(ids).stream().collect(
                java.util.stream.Collectors.toMap(Listing::getId,java.util.function.Function.identity()));
        var listings=ids.stream().map(byId::get).filter(java.util.Objects::nonNull).toList();
        var images=primaryImages(listings);
        var cards=catalogService.cardsForVariants(listings.stream().map(Listing::getCardVariantId).distinct().toList());
        var items=result.stream().filter(row->byId.containsKey(row.getId())).map(row->{
            var listing=byId.get(row.getId());
            return toSummary(listing,images.get(row.getId()),cards.get(listing.getCardVariantId()),null,row);
        }).toList();
        return new ListingView.Page<>(items,page,size,result.getTotalElements(),result.getTotalPages());
    }

    @Transactional
    public ListingView.Detail create(
            UUID sellerId,
            UUID englishVariantId,
            com.kant.cardhub.catalog.domain.CardLanguage language,
            CardCondition condition,
            com.kant.cardhub.listing.domain.Grading grading,
            String description,
            long price,
            long shippingFee,
            List<UUID> uploadSessionIds
    ) {
        requirePublication();
        activeUserLock.requireActive(sellerId);
        if (listingRepository.withdrawing(sellerId)) throw new BusinessException(ErrorCode.CONFLICT);
        sellers.requireReady(sellerId);
        UUID cardVariantId = catalogService.tradingEdition(englishVariantId, language);
        List<UploadView.Attachment> attachments = uploadService.attachUploads(sellerId, uploadSessionIds);
        Instant now = clock.instant();
        Listing listing = listingRepository.save(Listing.create(
                sellerId, cardVariantId, condition, grading, description, price, shippingFee, now
        ));
        List<ListingImage> images = new ArrayList<>(attachments.size());
        for (int index = 0; index < attachments.size(); index++) {
            UploadView.Attachment attachment = attachments.get(index);
            ListingImage image=ListingImage.create(listing.getId(),attachment.uploadSessionId(),attachment.storageKey(),index,now);
            image.setThumbnailStorageKey(attachment.thumbnailStorageKey());
            images.add(image);
        }
        checkCertificate(listing);
        imageRepository.saveAll(images);
        if (listingRepository.paused(sellerId)) listingRepository.deferNotification(listing.getId(),null);
        else eventPorts.forEach(port -> port.onPublished(
                listing.getId(), listing.getCardVariantId(), listing.getSellerId(), listing.getPrice()
        ));
        return toDetail(listing, images);
    }

    @Transactional
    public ListingView.Detail update(UUID sellerId, UUID listingId, CardCondition condition, String description, long price, long shippingFee) {
        return update(sellerId, listingId, condition, null, description, price, shippingFee, null);
    }

    @Transactional
    public ListingView.Detail update(
            UUID sellerId,
            UUID listingId,
            CardCondition condition,
            com.kant.cardhub.listing.domain.Grading grading,
            String description,
            long price,
            long shippingFee,
            Long expectedVersion
    ) {
        activeUserLock.requireActive(sellerId);
        Listing listing = lockOwned(sellerId, listingId);
        if (expectedVersion != null && expectedVersion != listing.getVersion()) {
            throw new BusinessException(ErrorCode.CONFLICT, "매물이 변경되었습니다. 새로고침 후 다시 시도해 주세요.");
        }
        String normalized = description == null || description.isBlank() ? null : description.trim();
        if (offers.hasCommitment(listingId) && (price > listing.getPrice()
                || listing.getShippingFee() != shippingFee || listing.getCardCondition() != condition
                || !Objects.equals(listing.getGrading(), grading)
                || !Objects.equals(listing.getDescription(), normalized))) {
            throw new BusinessException(ErrorCode.CONFLICT, "역제안 또는 합의가 유효한 동안에는 가격만 내릴 수 있습니다.");
        }
        long previousPrice = listing.getPrice();
        listing.update(sellerId, condition, grading, description, price, shippingFee, clock.instant());
        checkCertificate(listing);
        listingRepository.flush();
        if (previousPrice != price && listing.isReservable()) {
            if (listingRepository.paused(sellerId)) listingRepository.deferNotification(listing.getId(),previousPrice);
            else eventPorts.forEach(port -> port.onPriceChanged(
                    listing.getId(), listing.getCardVariantId(), listing.getSellerId(), previousPrice, price
            ));
        }
        return toDetail(listing);
    }

    @Transactional
    public ListingView.Detail hide(UUID sellerId, UUID listingId) {
        activeUserLock.requireActive(sellerId);
        Listing listing = lockUncommitted(sellerId, listingId);
        listing.hide(sellerId, clock.instant());
        offers.expireForBlockedListing(listingId, sellerId);
        listingRepository.flush();
        return toDetail(listing);
    }

    @Transactional
    public ListingView.Detail activate(UUID sellerId, UUID listingId) {
        requirePublication();
        activeUserLock.requireActive(sellerId);
        if (listingRepository.withdrawing(sellerId)) throw new BusinessException(ErrorCode.CONFLICT);
        sellers.requireReady(sellerId);
        Listing listing = lockOwned(sellerId, listingId);
        listing.activate(sellerId, clock.instant());
        checkCertificate(listing);
        listingRepository.flush();
        if (listingRepository.paused(sellerId)) listingRepository.deferNotification(listing.getId(),null);
        else eventPorts.forEach(port -> port.onPublished(
                listing.getId(), listing.getCardVariantId(), listing.getSellerId(), listing.getPrice()
        ));
        return toDetail(listing);
    }

    @Transactional
    public void delete(UUID sellerId, UUID listingId) {
        activeUserLock.requireActive(sellerId);
        lockUncommitted(sellerId, listingId).delete(sellerId, clock.instant());
        offers.expireForBlockedListing(listingId, sellerId);
    }

    private Listing lockOwned(UUID sellerId, UUID listingId) {
        Listing listing = listingRepository.findByIdForUpdate(listingId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LISTING_NOT_FOUND));
        if (!listing.getSellerId().equals(sellerId)) throw new BusinessException(ErrorCode.FORBIDDEN);
        return listing;
    }

    private Listing lockUncommitted(UUID sellerId, UUID listingId) {
        Listing listing = lockOwned(sellerId, listingId);
        if (offers.hasCommitment(listingId)) {
            throw new BusinessException(ErrorCode.CONFLICT, "역제안 또는 합의가 유효한 매물입니다.");
        }
        return listing;
    }

    public Listing requirePurchasable(UUID listingId) {
        Listing listing = find(listingId);
        if (!listing.isReservable() || listingRepository.unavailable(listingId)) {
            throw new BusinessException(ErrorCode.LISTING_INVALID_STATE);
        }
        return listing;
    }

    private Listing find(UUID listingId) {
        return listingRepository.findById(listingId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LISTING_NOT_FOUND));
    }

    private void checkCertificate(Listing listing) {
        var grade = listing.getGrading();
        if (grade == null || grade.getCertNumber() == null) return;
        listingRepository.lockCertificate(grade.getCompany() + ":" + grade.getCertNumber());
        if (listingRepository.certificateListed(grade.getCompany(), grade.getCertNumber(), listing.getId(), listing.getSellerId()))
            throw new BusinessException(ErrorCode.CONFLICT, "이미 판매 중인 감정 인증번호입니다.");
        listingRepository.flagOtherSellers(grade.getCompany(),grade.getCertNumber(),listing.getId(),listing.getSellerId());
    }

    private void requirePublication() {
        if (!publicationEnabled) {
            throw new BusinessException(ErrorCode.BUSINESS_RULE_VIOLATION, "현재 매물 등록과 재공개가 중단되어 있습니다.");
        }
    }

    private ListingView.Detail toDetail(Listing listing) {
        return toDetail(listing, imageRepository.findAllByListingIdOrderBySortOrderAsc(listing.getId()));
    }

    private ListingView.Detail toDetail(Listing listing, List<ListingImage> images) { return toDetail(listing,images,null); }

    private ListingView.Detail toDetail(Listing listing,List<ListingImage> images,UUID viewer) {
        var stats = listingRepository.sellerStats(listing.getSellerId());
        return new ListingView.Detail(
                listing.getId(), listing.getSellerId(), listing.getCardVariantId(), listing.getCardCondition(),
                listing.getDescription(), listing.getPrice(), listing.getShippingFee(), listing.getStatus(),
                listing.getModerationStatus(), listing.getEffectiveStatus(), listing.getBlockedAt(),
                null,
                images.stream().map(this::toImage).toList(), listing.getCreatedAt(), listing.getUpdatedAt(), listing.getGrading(),
                catalogService.cardsForVariants(List.of(listing.getCardVariantId())).get(listing.getCardVariantId()),
                stats==null?null:stats.getNickname(), stats==null?null:stats.getRating(),
                stats==null?null:stats.getReviewCount(), stats==null?null:stats.getSales(), listing.getVersion(),viewer==null?null:offers.activeForBuyer(listing.getId(),viewer),
                stats==null?null:stats.getReviewerCount(),listing.isOffersEnabled(),listing.getMinOfferPrice(),offers.agreed(listing.getId()),
                certificates.listing(listing.getId(),listing.getGrading())
        );
    }


    private ListingView.Summary toSummary(Listing listing, ListingImage primaryImage, CatalogView.VariantCard card,
                                          ListingRepository.PublicListing publicListing, ListingRepository.SellerListing own) {
        return new ListingView.Summary(
                listing.getId(), listing.getSellerId(), listing.getCardVariantId(), listing.getCardCondition(),
                listing.getPrice(), listing.getShippingFee(), listing.getStatus(),
                listing.getModerationStatus(), listing.getEffectiveStatus(), listing.getBlockedAt(),
                null,
                primaryImage == null ? null : objectStorage.publicUrl(primaryImage.getThumbnailStorageKey()==null?primaryImage.getStorageKey():primaryImage.getThumbnailStorageKey()),
                listing.getCreatedAt(), listing.getGrading(), card,
                publicListing == null ? null : publicListing.getSellerNickname(),
                publicListing == null ? null : publicListing.getSellerRating(),
                publicListing == null ? null : publicListing.getSellerReviewCount(),
                publicListing == null ? null : publicListing.getSellerConfirmedSales(),
                publicListing == null ? null : publicListing.getPhotoCount(),
                listing.getDescription(), listing.getVersion(),
                own==null?null:own.getPendingOfferCount(),own==null?null:own.getMedian30d(),own==null?null:own.getVolume30d(),publicListing==null?null:publicListing.getReviewerCount(),
                listing.isOffersEnabled(),listing.getMinOfferPrice()
        );
    }

    private ListingView.Image toImage(ListingImage image) {
        return new ListingView.Image(
                image.getId(), objectStorage.publicUrl(image.getStorageKey()), image.getSortOrder(),
                objectStorage.publicUrl(image.getThumbnailStorageKey()==null?image.getStorageKey():image.getThumbnailStorageKey()), image.getSide()
        );
    }

    private Map<UUID, ListingImage> primaryImages(List<Listing> listings) {
        if (listings.isEmpty()) return Map.of();
        Map<UUID, ListingImage> result = new HashMap<>();
        imageRepository.findAllByListingIdInOrderByListingIdAscSortOrderAsc(
                listings.stream().map(Listing::getId).toList()
        ).forEach(image -> result.putIfAbsent(image.getListingId(), image));
        return result;
    }

    private static void validateRange(Long minPrice, Long maxPrice) {
        if ((minPrice != null && minPrice < 0)
                || (maxPrice != null && maxPrice < 0)
                || (minPrice != null && maxPrice != null && minPrice > maxPrice)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "가격 검색 범위가 올바르지 않습니다.");
        }
    }
}
