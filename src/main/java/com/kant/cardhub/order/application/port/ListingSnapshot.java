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
        com.kant.cardhub.listing.domain.Grading grading
) {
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
