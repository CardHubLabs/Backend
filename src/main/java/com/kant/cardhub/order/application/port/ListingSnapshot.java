package com.kant.cardhub.order.application.port;

import java.util.UUID;

public record ListingSnapshot(
        UUID id,
        UUID sellerId,
        UUID cardVariantId,
        String title,
        long price,
        long shippingFee,
        String cardCondition,
        String primaryImageStorageKey,
        com.kant.cardhub.listing.domain.Grading grading,
        String language,
        UUID englishVariantId
) {
    public ListingSnapshot(UUID id, UUID sellerId, UUID cardVariantId, String title, long price, long shippingFee, String condition, String image,
            com.kant.cardhub.listing.domain.Grading grading) {
        this(id,sellerId,cardVariantId,title,price,shippingFee,condition,image,grading,null,null);
    }

    public ListingSnapshot(UUID id, UUID sellerId, UUID cardVariantId, String title, long price, long shippingFee, String cardCondition, String primaryImageStorageKey) { this(id,sellerId,cardVariantId,title,price,shippingFee,cardCondition,primaryImageStorageKey,null); }
    public ListingSnapshot(
            UUID id,
            UUID sellerId,
            UUID cardVariantId,
            String title,
            long price,
            long shippingFee
    ) {
        this(id, sellerId, cardVariantId, title, price, shippingFee, "MINT", null);
    }
}
