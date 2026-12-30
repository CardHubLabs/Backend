package com.kant.cardhub.catalog.application;

import com.kant.cardhub.catalog.domain.GameCode;
import com.kant.cardhub.catalog.domain.CardLanguage;
import com.kant.cardhub.catalog.domain.PrintType;
import com.kant.cardhub.catalog.domain.VersionType;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class CatalogView {
    private CatalogView() {
    }

    public record Game(UUID id, String name, String slug, GameCode code) {}
    public record Set(UUID id, UUID gameId, String name, String code, LocalDate releasedAt) {}
    public record Pack(String key, GameCode gameCode, String nameKo, List<UUID> setIds, List<PackEdition> editions) {}
    public record PackEdition(CardLanguage language, List<UUID> setIds, long cardCount, long listedCardCount) {}
    public record OtherAsk(UUID variantId, CardLanguage language,long price,long count) {}
    public record EditionAsk(CardLanguage language, long price, UUID variantId) {}
    public record PrintingEdition(CardLanguage language, UUID cardId, UUID variantId, boolean sellerDeclared, UUID officialVariantId) {
        public PrintingEdition(CardLanguage language, UUID cardId, UUID variantId) {
            this(language,cardId,variantId,false,null);
        }
    }
    public record CardSummary(
            UUID id,
            UUID cardSetId,
            String name,
            String cardNumber,
            String nameKo,
            String nameEn,
            String nameJa,
            String rarity,
            String detailStatus,
            String imageUrl,
            String thumbnailUrl,
            GameCode gameCode,
            String setName,
            Long activeLowestAsk,
            String setNameKo,
            List<EditionAsk> activeAsks,
            UUID editionVariantId, VersionType editionVersionType, PrintType printType, String sourceName, String category, String energyType,
            com.kant.cardhub.market.reference.ReferencePriceStore.Quote referencePrice, List<OtherAsk> otherAsks, List<String> colors, Integer cost, String cardType,
            long views7d, long views30d, long watches30d
    ) {}
    public record Variant(
            UUID id,
            CardLanguage language,
            String version,
            String rarity,
            String imageUrl,
            UUID cardId,
            VersionType versionType,
            PrintType printType,
            boolean listable,
            String sourceImageId,
            String effect,
            String gameAttributes,
            String thumbnailUrl, boolean sellerDeclared, UUID englishVariantId, String sourceName
    ) {}
    public record CardDetail(
            UUID id,
            UUID cardSetId,
            String name,
            String cardNumber,
            String nameKo,
            String nameEn,
            String nameJa,
            String rarity,
            List<Variant> variants,
            String detailStatus,
            String imageUrl,
            String thumbnailUrl,
            GameCode gameCode,
            String setName,
            String setNameKo, String category, String energyType
    ) {}
    public record VariantCard(UUID id, String name, CardLanguage language, String version, PrintType printType,
            UUID variantId,UUID setId,String setName,String cardNumber,String rarity,VersionType versionType,
            String sourceName,String imageUrl,UUID englishVariantId) {}
    public record Page<T>(List<T> items, int page, int size, long totalElements, int totalPages) {}
}
