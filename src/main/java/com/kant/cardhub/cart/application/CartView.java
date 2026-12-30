package com.kant.cardhub.cart.application;

import com.kant.cardhub.listing.domain.ListingStatus;
import com.kant.cardhub.listing.domain.ListingEffectiveStatus;
import com.kant.cardhub.listing.domain.ListingModerationStatus;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record CartView(List<SellerGroup> sellerGroups, List<Item> unavailableItems, int itemCount) {
    public record SellerGroup(
            UUID sellerId,
            List<Item> items,
            long itemsTotal,
            long shippingFee,
            long orderTotal,long reviewerCount
    ) {}

    public record Item(
            UUID cartItemId,
            UUID listingId,
            UUID sellerId,
            UUID cardVariantId,
            long price,
            long shippingFee,
            ListingStatus listingStatus,
            boolean available,
            Instant addedAt,
            ListingStatus status,
            ListingModerationStatus moderationStatus,
            @Schema(description = "BLOCKED가 lifecycle status에 우선합니다. 실제 주문 가능 여부는 available을 확인합니다.",
                    allowableValues = {"ACTIVE", "HIDDEN", "RESERVED", "SOLD", "DELETED", "BLOCKED"})
            ListingEffectiveStatus effectiveStatus,
            com.kant.cardhub.catalog.application.CatalogView.VariantCard card
    ) {}
}
