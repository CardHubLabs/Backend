package com.kant.cardhub.alert.application;

import java.util.OptionalLong;
import java.util.UUID;

/** Read-only boundary to the listing module. */
public interface ListingPriceReader {
    default String cardName(UUID variant) { return "관심 카드"; }


    OptionalLong currentActivePrice(UUID listingId);

    OptionalLong currentActiveLowestPrice(UUID cardVariantId);

    OptionalLong currentActiveLowestPrice(UUID cardVariantId, String segment);

    java.util.Optional<UUID> activeListingVariant(UUID listingId);
}
