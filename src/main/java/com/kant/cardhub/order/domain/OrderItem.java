package com.kant.cardhub.order.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "order_items")
public class OrderItem {

    @Id
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "order_id", nullable = false)
    private Order order;

    @Column(name = "listing_id", nullable = false)
    private UUID listingId;

    @Column(name = "card_variant_id", nullable = false)
    private UUID cardVariantId;

    @Column(name = "listing_title", nullable = false, length = 200)
    private String listingTitle;

    @Column(name = "unit_price", nullable = false)
    private long unitPrice;
    @Column(name="returned_at") private java.time.Instant returnedAt;
    public java.time.Instant getReturnedAt(){return returnedAt;}
    public boolean isReturned(){return returnedAt!=null;}

    @Column(name = "reserved_offer_id")
    private UUID reservedOfferId;

    @Column(name = "list_price")
    private Long listPrice;

    @Column(name = "source_offer_id")
    private UUID sourceOfferId;

    @Column(name = "card_condition_snapshot", length = 40)
    private String cardConditionSnapshot;

    @jakarta.persistence.Embedded
    private com.kant.cardhub.listing.domain.Grading grading;

    @Column(name = "shipping_fee_snapshot", nullable = false)
    private long shippingFeeSnapshot;

    @Column(name = "primary_image_storage_key", length = 500)
    private String primaryImageStorageKey;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    private String languageSnapshot;
    private UUID englishVariantSnapshot;
    public String getLanguageSnapshot() { return languageSnapshot; }
    public UUID getEnglishVariantSnapshot() { return englishVariantSnapshot; }

    protected OrderItem() {
    }

    OrderItem(Order order, OrderItemDraft draft, Instant now) {
        this.id = UUID.randomUUID();
        this.order = order;
        this.listingId = draft.listingId();
        this.cardVariantId = draft.cardVariantId();
        this.listingTitle = draft.listingTitle();
        this.unitPrice = draft.price();
        this.reservedOfferId = draft.sourceOfferId();
        this.cardConditionSnapshot = draft.cardConditionSnapshot();
        this.grading = draft.grading();
        this.languageSnapshot = draft.language();
        this.englishVariantSnapshot = draft.englishVariantId();
        this.shippingFeeSnapshot = draft.shippingFee();
        this.primaryImageStorageKey = draft.primaryImageStorageKey();
        this.createdAt = now;
    }

    public UUID getId() {
        return id;
    }

    public UUID getListingId() {
        return listingId;
    }

    public UUID getCardVariantId() {
        return cardVariantId;
    }

    public String getListingTitle() {
        return listingTitle;
    }

    public long getUnitPrice() {
        return unitPrice;
    }

    public UUID getSourceOfferId() { return sourceOfferId == null ? reservedOfferId : sourceOfferId; }
    public void settleOffer() {
        if (reservedOfferId != null) sourceOfferId = reservedOfferId;
    }
    public void snapshotListPrice(long price) {
        if (price > unitPrice) listPrice = price;
    }
    public Long getListPrice() { return listPrice; }
    public com.kant.cardhub.listing.domain.Grading getGrading() { return grading; }
    public String getCardConditionSnapshot() { return cardConditionSnapshot; }
    public long getShippingFeeSnapshot() { return shippingFeeSnapshot; }
    public String getPrimaryImageStorageKey() { return primaryImageStorageKey; }
}
