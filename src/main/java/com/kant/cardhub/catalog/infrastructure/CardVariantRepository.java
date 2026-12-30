package com.kant.cardhub.catalog.infrastructure;

import com.kant.cardhub.catalog.domain.CardVariant;
import com.kant.cardhub.catalog.domain.GameCode;
import com.kant.cardhub.catalog.domain.CardLanguage;
import com.kant.cardhub.catalog.domain.PrintType;
import com.kant.cardhub.catalog.domain.VersionType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface CardVariantRepository extends JpaRepository<CardVariant, UUID> {
    @Query(value="""
            select exists(select 1 from listings where card_variant_id=:id)
                or exists(select 1 from external_printings where variant_id=:id)
                or exists(select 1 from reference_prices where variant_id=:id)
            """,nativeQuery=true)
    boolean inUse(UUID id);

    java.util.Optional<CardVariant> findByOfficialVariantId(UUID id);

    @Query(value="select exists(select 1 from listings where card_variant_id=:id)",nativeQuery=true)
    boolean hasListings(UUID id);

    interface EditionCandidate {
        UUID getVariantId();
        String getCardName();
        String getSetName();
        String getNumber();
        String getVersion();
        String getImageUrl();
        UUID getTradingId();
        boolean getHasListings();
    }

    @Query(value="""
        select v.id as "variantId",coalesce(c.name_ko,c.name) as "cardName",s.name as "setName",
            c.card_number as "number",v.version,v.image_url as "imageUrl",d.id as "tradingId",
            exists(select from listings l where l.card_variant_id=v.id) as "hasListings"
        from card_variants en join cards ec on ec.id=en.card_id join card_sets es on es.id=ec.card_set_id
        join card_sets s on s.game_id=es.game_id join cards c on c.card_set_id=s.id
        join card_variants v on v.card_id=c.id and v.version_type=en.version_type and v.print_type=en.print_type
        left join card_variants d on d.english_variant_id=en.id and d.language=v.language and d.seller_declared
        where en.id=:anchor and en.language='EN' and v.language=:language and not v.seller_declared
          and v.english_variant_id is null and not exists(select from card_variants x where x.official_variant_id=v.id)
          and ((:q='' and (c.card_number=ec.card_number or c.name_ko=ec.name_ko or c.name=ec.name))
               or (:q<>'' and cardhub_matches(:q,concat_ws(' ',c.name,c.name_ko,c.card_number,v.version,s.name))))
        order by (c.card_number=ec.card_number) desc nulls last,c.name,v.id limit 50
        """,nativeQuery=true)
    List<EditionCandidate> candidates(UUID anchor,String language,String q);

    @Query(value="""
        select * from card_variants v where v.card_id=:cardId
          and not exists(select 1 from blocked_printings b where b.id=v.id) order by language,version
        """,nativeQuery=true)
    List<CardVariant> findAllByCardIdOrderByLanguageAscVersionAsc(UUID cardId);
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from CardVariant v where v.id=:id")
    java.util.Optional<CardVariant> lockPrinting(UUID id);

    List<CardVariant> findAllByEnglishVariantId(UUID englishVariantId);

    @Query("""
            select s.gameId from CardVariant v, Card c, CardSet s
            where v.id = :variantId and v.cardId = c.id and c.cardSetId = s.id
            """)
    UUID gameIdOf(@Param("variantId") UUID variantId);

    @Query(value = """
            select v
              from CardVariant v, Card c, CardSet s, CardGame g
             where v.cardId = c.id
               and c.cardSetId = s.id
               and s.gameId = g.id
               and (:gameId is null or g.id = :gameId)
               and (:gameCode is null or g.code = :gameCode)
               and (:setId is null or s.id = :setId)
               and (:cardId is null or c.id = :cardId)
               and (:language is null or v.language = :language)
               and (:versionType is null or v.versionType = :versionType)
               and (:printType is null or v.printType = :printType)
               and (:listable is null or v.listable = :listable)
               and (:rarity is null or lower(c.rarity) = lower(:rarity))
               and (:legacyVariantRarity is null or lower(v.rarity) = lower(:legacyVariantRarity))
               and (:query is null
                    or lower(c.name) like lower(concat('%', :query, '%'))
                    or lower(c.nameKo) like lower(concat('%', :query, '%'))
                    or lower(c.nameEn) like lower(concat('%', :query, '%'))
                    or lower(c.nameJa) like lower(concat('%', :query, '%'))
                    or lower(c.cardNumber) like lower(concat('%', :query, '%')))
             order by c.name asc, c.cardNumber asc, v.language asc, v.version asc, v.id asc
            """,
            countQuery = """
            select count(v)
              from CardVariant v, Card c, CardSet s, CardGame g
             where v.cardId = c.id
               and c.cardSetId = s.id
               and s.gameId = g.id
               and (:gameId is null or g.id = :gameId)
               and (:gameCode is null or g.code = :gameCode)
               and (:setId is null or s.id = :setId)
               and (:cardId is null or c.id = :cardId)
               and (:language is null or v.language = :language)
               and (:versionType is null or v.versionType = :versionType)
               and (:printType is null or v.printType = :printType)
               and (:listable is null or v.listable = :listable)
               and (:rarity is null or lower(c.rarity) = lower(:rarity))
               and (:legacyVariantRarity is null or lower(v.rarity) = lower(:legacyVariantRarity))
               and (:query is null
                    or lower(c.name) like lower(concat('%', :query, '%'))
                    or lower(c.nameKo) like lower(concat('%', :query, '%'))
                    or lower(c.nameEn) like lower(concat('%', :query, '%'))
                    or lower(c.nameJa) like lower(concat('%', :query, '%'))
                    or lower(c.cardNumber) like lower(concat('%', :query, '%')))
            """)
    Page<CardVariant> search(
            @Param("gameId") UUID gameId,
            @Param("gameCode") GameCode gameCode,
            @Param("setId") UUID setId,
            @Param("cardId") UUID cardId,
            @Param("language") CardLanguage language,
            @Param("versionType") VersionType versionType,
            @Param("printType") PrintType printType,
            @Param("listable") Boolean listable,
            @Param("rarity") String rarity,
            @Param("legacyVariantRarity") String legacyVariantRarity,
            @Param("query") String query,
            Pageable pageable
    );
}
