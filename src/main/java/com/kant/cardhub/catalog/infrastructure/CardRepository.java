package com.kant.cardhub.catalog.infrastructure;

import com.kant.cardhub.catalog.domain.Card;
import com.kant.cardhub.catalog.domain.CardLanguage;
import com.kant.cardhub.catalog.domain.GameCode;
import com.kant.cardhub.catalog.domain.VersionType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface CardRepository extends JpaRepository<Card, UUID> {

    String PUBLIC_ASK = """
            exists (select a.id from AvailableListing a where a.id=l.id)
            and l.status = com.kant.cardhub.listing.domain.ListingStatus.ACTIVE
            and l.moderationStatus = com.kant.cardhub.listing.domain.ListingModerationStatus.CLEAR
            """;

    @Query("""
            select c.cardSetId as setId, count(c.id) as cardCount from Card c
             where c.cardSetId in :setIds group by c.cardSetId
            """)
    List<SetCount> setCounts(@Param("setIds") List<UUID> setIds);

    @Query("""
            select c.cardSetId as setId, v.language as language, count(distinct c.id) as cardCount
              from Card c, CardVariant v where v.cardId = c.id and c.cardSetId in :setIds
               and (:versionType is null or v.versionType = :versionType)
             group by c.cardSetId, v.language
            """)
    List<EditionCount> editionCounts(@Param("setIds") List<UUID> setIds, @Param("versionType") VersionType versionType);

    @Query("""
            select c.cardSetId as setId, v.language as language, count(distinct c.id) as cardCount
              from Card c, CardVariant v, Listing l
             where v.cardId = c.id and l.cardVariantId = v.id and c.cardSetId in :setIds
               and (:versionType is null or v.versionType = :versionType) and
            """ + PUBLIC_ASK + " group by c.cardSetId, v.language")
    List<EditionCount> listedEditionCounts(@Param("setIds") List<UUID> setIds, @Param("versionType") VersionType versionType);

    @Query("""
            select v.cardId as cardId, v.id as variantId, v.language as language, min(l.price) as price
              from CardVariant v, Listing l where l.cardVariantId = v.id and v.cardId in :cardIds
               and (:versionType is null or v.versionType = :versionType)
               and (:language is null or v.language = :language) and
            """ + PUBLIC_ASK + """
             group by v.cardId, v.id, v.language order by min(l.price), v.id
            """)
    List<Ask> activeAsks(@Param("cardIds") List<UUID> cardIds, @Param("versionType") VersionType versionType,
                         @Param("language") CardLanguage language);

    @Query("""
            select en.id as cardId,v.id as variantId,v.language as language,min(l.price) as price
            from CardVariant en, CardVariant v, Listing l
            where en.id in :anchors and (v.id=en.id or v.englishVariantId=en.id) and l.cardVariantId=v.id and
            """ + PUBLIC_ASK + """
            and l.price between :minPrice and :maxPrice and (:conditionRank<0 or case cast(l.cardCondition as String)
              when 'MINT' then 0 when 'NEAR_MINT' then 1 when 'LIGHT_PLAYED' then 2
              when 'MODERATELY_PLAYED' then 3 when 'HEAVILY_PLAYED' then 4 else 5 end <= :conditionRank)
            group by en.id,v.id,v.language order by min(l.price),v.id
            """)
    List<Ask> asksForPrintings(List<UUID> anchors,int conditionRank,long minPrice,long maxPrice);

    @Query("""
            select distinct c.rarity from Card c, CardSet s, CardGame g
             where c.cardSetId = s.id and s.gameId = g.id and g.code = :gameCode
               and c.rarity is not null and c.rarity <> ''
            """)
    List<String> rarities(@Param("gameCode") GameCode gameCode);


    interface SetCount {
        UUID getSetId();
        long getCardCount();
    }

    interface EditionCount extends SetCount {
        CardLanguage getLanguage();
    }

    interface Ask {
        UUID getCardId();
        UUID getVariantId();
        CardLanguage getLanguage();
        long getPrice();
    }
}
