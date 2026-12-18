package com.kant.cardhub.catalog.infrastructure;

import com.kant.cardhub.catalog.domain.Card;
import com.kant.cardhub.catalog.domain.CardLanguage;
import com.kant.cardhub.catalog.domain.CardVariant;
import com.kant.cardhub.catalog.domain.GameCode;
import com.kant.cardhub.catalog.domain.VersionType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface CardRepository extends JpaRepository<Card, UUID> {

    String PUBLIC_ASK = """
            exists (select u.id from User u where u.id=l.sellerId and not u.shopPaused and u.status=com.kant.cardhub.user.domain.UserStatus.ACTIVE)
            and l.status = com.kant.cardhub.listing.domain.ListingStatus.ACTIVE
            and l.moderationStatus = com.kant.cardhub.listing.domain.ListingModerationStatus.CLEAR
            """;

    String LOWEST_ASK = """
            (select min(l.price) from Listing l, CardVariant v
             where l.cardVariantId = v.id and v.cardId = c.id
               and (:versionType is null or v.versionType = :versionType)
               and (:language is null or v.language = :language)
               and
            """ + PUBLIC_ASK + ")";

    String FILTERS = """
            where s.id = c.cardSetId
              and (:limitedToSets = false or c.cardSetId in :setIds)
              and (:gameCode is null or exists (
                  select g.id from CardGame g where g.id = s.gameId and g.code = :gameCode))
              and (:rarity = '' or upper(c.rarity) = :rarity)
              and (:query = '' or cast(function('cardhub_matches',:query,
                   concat(coalesce(c.name,''),' ',coalesce(c.nameKo,''),' ',coalesce(c.nameEn,''),' ',
                     coalesce(c.nameJa,''),' ',c.cardNumber,' ',s.name,' ',coalesce(c.rarity,''))) as Boolean)=true)
              and ((:versionType is null and (:language is null or s.code like concat(:sourcePrefix, '%')))
                   or exists (select v.id from CardVariant v where v.cardId = c.id
                     and (:language is null or v.language = :language)
                     and (:versionType is null or v.versionType = :versionType)))
            """
            + " and (:onlyListed = false or " + LOWEST_ASK + """
              is not null or (:language=com.kant.cardhub.catalog.domain.CardLanguage.EN and exists(
                 select l.id from Listing l, CardVariant v, CardVariant en
                  where en.cardId=c.id and v.englishVariantId=en.id and l.cardVariantId=v.id
                    and (:versionType is null or en.versionType=:versionType) and
            """ + PUBLIC_ASK + ")))"
            + " and (:minPrice is null or " + LOWEST_ASK + " >= :minPrice)"
            + " and (:maxPrice is null or " + LOWEST_ASK + " <= :maxPrice)";

    @Query(value = "select c as card, " + LOWEST_ASK + " as lowestAsk from Card c, CardSet s " + FILTERS + """
            order by
                 case when :sort = 'price-asc' then
            """ + LOWEST_ASK + """
                 end asc nulls last,
                 case when :sort = 'price-desc' then
            """ + LOWEST_ASK + """
                 end desc nulls last,
                 case when :sort = 'set-order' then s.name end,
                 case when :sort = 'set-order' then c.cardNumber end,
                 case when :sort = 'name' then coalesce(c.nameKo, c.name) end,
                 case when :query <> '' and (
                 lower(c.name) like lower(concat(:query, '%')) escape '!'
                 or lower(c.nameKo) like lower(concat(:query, '%')) escape '!'
                 or lower(c.nameEn) like lower(concat(:query, '%')) escape '!'
                 or lower(c.nameJa) like lower(concat(:query, '%')) escape '!'
                 or lower(c.cardNumber) like lower(concat(:query, '%')) escape '!') then 0 else 1 end,
                 c.name, c.cardNumber, c.id
            """, countQuery = "select count(c) from Card c, CardSet s " + FILTERS)
    Page<SearchRow> search(@Param("limitedToSets") boolean limitedToSets, @Param("setIds") List<UUID> setIds,
                      @Param("gameCode") GameCode gameCode,
                      @Param("query") String query, @Param("rarity") String rarity,
                      @Param("language") CardLanguage language, @Param("sourcePrefix") String sourcePrefix,
                      @Param("versionType") VersionType versionType, @Param("onlyListed") boolean onlyListed,
                      @Param("minPrice") Long minPrice, @Param("maxPrice") Long maxPrice, @Param("sort") String sort,
                      Pageable pageable);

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
            group by en.id,v.id,v.language order by min(l.price),v.id
            """)
    List<Ask> asksForPrintings(List<UUID> anchors);

    @Query("""
            select v from CardVariant v where v.cardId in :cardIds and (:language is null or v.language = :language)
              and (:versionType is null or v.versionType = :versionType)
             order by case when v.imageUrl is null then 1 else 0 end, v.version, v.id
            """)
    List<CardVariant> editionPrintings(@Param("cardIds") List<UUID> cardIds, @Param("language") CardLanguage language,
                                       @Param("versionType") VersionType versionType);

    @Query("""
            select distinct c.rarity from Card c, CardSet s, CardGame g
             where c.cardSetId = s.id and s.gameId = g.id and g.code = :gameCode
               and c.rarity is not null and c.rarity <> ''
            """)
    List<String> rarities(@Param("gameCode") GameCode gameCode);

    interface SearchRow {
        Card getCard();
        Long getLowestAsk();
    }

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
