package com.kant.cardhub.alert.infrastructure;

import com.kant.cardhub.alert.application.ListingPriceReader;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.util.OptionalLong;
import java.util.UUID;

@Repository
public class JpaListingPriceReader implements ListingPriceReader {

    private final EntityManager entityManager;

    public JpaListingPriceReader(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public String cardName(UUID variant) {
        return (String)entityManager.createNativeQuery("""
                select coalesce(c.name_ko,v.source_name,c.name) from cards c
                join card_variants v on v.card_id=c.id where v.id=:id
                """).setParameter("id",variant).getResultStream().findFirst().orElse(null);
    }

    @Override
    public OptionalLong currentActivePrice(UUID listingId) {
        Object value = entityManager.createNativeQuery("""
                        SELECT price
                          FROM available_listings
                         WHERE id = :listingId
                           AND status = 'ACTIVE'
                           AND moderation_status = 'CLEAR'
                        """)
                .setParameter("listingId", listingId)
                .getResultStream()
                .findFirst()
                .orElse(null);
        return value == null ? OptionalLong.empty() : OptionalLong.of(((Number) value).longValue());
    }

    @Override
    public OptionalLong currentActiveLowestPrice(UUID cardVariantId) {
        return currentActiveLowestPrice(cardVariantId, "*");
    }

    @Override
    public OptionalLong currentActiveLowestPrice(UUID cardVariantId, String segment) {
        Object value = entityManager.createNativeQuery("""
                        SELECT MIN(price)
                          FROM available_listings
                         WHERE card_variant_id = :cardVariantId
                           AND (:segment = '*' OR :segment = coalesce(card_condition,
                                concat(grading_company,':',grading_grade,':',grading_label)))
                           AND status = 'ACTIVE'
                           AND moderation_status = 'CLEAR'
                        """)
                .setParameter("cardVariantId", cardVariantId)
                .setParameter("segment", segment)
                .getSingleResult();
        return value == null ? OptionalLong.empty() : OptionalLong.of(((Number) value).longValue());
    }

    @Override
    public java.util.Optional<UUID> activeListingVariant(UUID listingId) {
        Object value = entityManager.createNativeQuery("""
                        SELECT card_variant_id
                          FROM available_listings
                         WHERE id = :listingId
                           AND status = 'ACTIVE'
                           AND moderation_status = 'CLEAR'
                        """)
                .setParameter("listingId", listingId)
                .getResultStream()
                .findFirst()
                .orElse(null);
        if (value == null) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(value instanceof UUID uuid
                ? uuid : UUID.fromString(String.valueOf(value)));
    }
}
