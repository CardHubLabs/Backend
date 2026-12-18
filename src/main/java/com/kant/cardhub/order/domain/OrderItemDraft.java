package com.kant.cardhub.order.domain;

import java.util.UUID;

public record OrderItemDraft(
        UUID listingId,
        UUID cardVariantId,
        String listingTitle,
        long price,
        long shippingFee,
        UUID sourceOfferId,
        String cardConditionSnapshot,
        String primaryImageStorageKey,
        com.kant.cardhub.listing.domain.Grading grading,
        String language,
        UUID englishVariantId
) {
    public OrderItemDraft(UUID listingId, UUID cardVariantId, String title, long price, long shippingFee, UUID offer, String condition, String image,
            com.kant.cardhub.listing.domain.Grading grading) {
        this(listingId,cardVariantId,title,price,shippingFee,offer,condition,image,grading,null,null);
    }

    public OrderItemDraft(UUID listingId, UUID cardVariantId, String listingTitle, long price, long shippingFee, UUID sourceOfferId, String cardConditionSnapshot, String primaryImageStorageKey) { this(listingId,cardVariantId,listingTitle,price,shippingFee,sourceOfferId,cardConditionSnapshot,primaryImageStorageKey,null); }
    public OrderItemDraft(
            UUID listingId,
            UUID cardVariantId,
            String listingTitle,
            long price,
            long shippingFee
    ) {
        this(listingId, cardVariantId, listingTitle, price, shippingFee, null, "MINT", null);
    }

    public OrderItemDraft {
        if (listingId == null || cardVariantId == null) {
            throw new IllegalArgumentException("listingId and cardVariantId are required");
        }
        if (price < 0 || shippingFee < 0) {
            throw new IllegalArgumentException("price and shippingFee must not be negative");
        }
        if (grading != null && cardConditionSnapshot != null) throw new IllegalArgumentException("Graded snapshots cannot have a raw condition");
        listingTitle = listingTitle == null ? "" : listingTitle;
        if (grading == null && (cardConditionSnapshot == null || cardConditionSnapshot.isBlank())) {
            throw new IllegalArgumentException("cardConditionSnapshot is required");
        }
    }
}
