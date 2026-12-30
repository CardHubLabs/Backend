package com.kant.cardhub.catalog.infrastructure;

import com.kant.cardhub.catalog.domain.*;
import com.kant.cardhub.catalog.sync.CatalogNames;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.*;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.catalog.application.CatalogView;
import com.kant.cardhub.market.reference.ReferencePriceStore;
import com.kant.cardhub.listing.domain.CardCondition;

/** Select the displayed printing before filtering, sorting, counting or paging. */
@Repository
public class CatalogSearch {
    private final NamedParameterJdbcTemplate db;
    private final ReferencePriceStore prices;
    public CatalogSearch(NamedParameterJdbcTemplate db,ReferencePriceStore prices) { this.db=db; this.prices=prices; }

    public record Row(UUID card, UUID printing, Long price, long count,ReferencePriceStore.Quote quote,String colors,Integer cost,String cardType,long views7d,long views30d,long watches30d) {}
    public record Result(List<Row> rows, long total) {}

    private static final String SEARCH = """
        WITH base AS (
            SELECT c.id,c.name,c.name_ko,c.name_en,c.name_ja,c.card_number,c.image_url,c.rarity,
                   s.name AS set_name,s.code,g.code AS game,
                   concat_ws(' ',c.name,c.name_ko,c.name_en,c.name_ja,c.card_number,s.name,regexp_replace(s.code,'^(TCGDEX|OPTCG):[A-Z]+:',''),n.name_ko,c.rarity,
                       case s.code when 'TCGDEX:EN:sv03' then 'SV3 OBF' when 'TCGDEX:EN:sv07' then 'SV7 SCR' end) AS words,
                   CASE g.code WHEN 'POKEMON' THEN :pokemon WHEN 'ONE_PIECE' THEN :onepiece ELSE :q END AS alias
            FROM cards c JOIN card_sets s ON s.id=c.card_set_id JOIN card_games g ON g.id=s.game_id
            LEFT JOIN catalog_set_names n ON n.code=s.code
            WHERE (:allSets OR s.id IN (:sets)) AND (:game='' OR g.code=:game)
        ), matches AS (
            SELECT b.*,CASE WHEN :q='' THEN 0
               WHEN catalog_key(b.card_number)=catalog_key(:q) OR lower(:q) IN
                    (lower(b.name),lower(b.name_ko),lower(b.name_en),lower(b.name_ja)) THEN 0
               WHEN starts_with(lower(b.name),lower(b.alias)) OR starts_with(lower(b.name_ko),lower(:q))
                    OR starts_with(lower(b.card_number),lower(:q)) THEN 1 ELSE 2 END AS relevance
            FROM base b
        ), filtered AS (
            SELECT card_variant_id,price FROM available_listings
            WHERE (:condition<0 OR raw_condition_rank(card_condition)<=:condition)
              AND (:minPrice<0 OR price>=:minPrice) AND (:maxPrice<0 OR price<=:maxPrice)
        ), offers AS (
            SELECT v.id,min(l.price) AS price FROM filtered l
            JOIN card_variants v ON v.id=l.card_variant_id GROUP BY v.id
            UNION ALL
            SELECT v.english_variant_id,min(l.price) FROM filtered l
            JOIN card_variants v ON v.id=l.card_variant_id
            WHERE :lang='EN' AND v.english_variant_id IS NOT NULL GROUP BY v.english_variant_id
        ), choices AS (
            SELECT b.*,v.id AS printing,a.price,v.image_url AS artwork,v.version,v.source_name as printing_name,
                v.op_colors,v.op_cost,v.op_type,
                case when :q<>'' and lower(v.source_name)=lower(:q) then 0
                     when :q<>'' and strpos(lower(v.source_name),lower(b.alias))>0 then 1 else 2 end printing_rank,
                case when v.version_type='NORMAL' then 0 else 1 end as edition_rank,
                case when v.print_type='REVERSE_HOLO' or v.game_attributes ~* '"(stamp|stamps|foil|subtype)"[ ]*:'
                     or v.version ~* '1st|first.edition|shadowless' then 1 else 0 end as special_rank
            FROM matches b LEFT JOIN card_variants v ON v.card_id=b.id
                AND NOT EXISTS(SELECT FROM blocked_printings b2 WHERE b2.id=v.id)
                AND (:lang='' OR v.language=:lang) AND (:kind='' OR v.version_type=:kind)
            LEFT JOIN (SELECT id,min(price) AS price FROM offers GROUP BY id) a ON a.id=v.id
            WHERE (v.id IS NOT NULL OR (:kind='' AND (:lang='' OR starts_with(b.code,:prefix))))
              AND (:rarity='' OR upper(coalesce(v.rarity,b.rarity))=:rarity)
              AND (:cost<0 OR v.op_cost=:cost) AND (:type='' OR v.op_type=:type)
              AND (:color='' OR :color=ANY(string_to_array(v.op_colors,',')))
              AND (:q='' OR catalog_match(b.words,v.source_name,:q,b.alias))
              AND (NOT :listed OR a.price IS NOT NULL)
        ), chosen AS (
            SELECT DISTINCT ON (id) * FROM choices
            ORDER BY id, CASE WHEN :byPrice THEN price END ASC NULLS LAST, printing_rank,
                edition_rank,special_rank,(artwork=image_url) DESC NULLS LAST, artwork IS NULL,version,printing
        )
        """;

    private static final String ORDER = """
        SELECT page.*,q.* FROM (SELECT slice.*,row_number() over () AS original_row FROM (
        SELECT c.id,c.printing,c.price,c.op_colors,c.op_cost,c.op_type,count(*) OVER () AS total,
               i.views7d,i.views30d,i.watches30d
        FROM chosen c LEFT JOIN card_interest i ON i.card_id=c.id LEFT JOIN raw_reference_quotes q ON :sort='reference-desc' AND q.target_id=c.printing
        ORDER BY CASE WHEN :sort='popular' THEN coalesce(i.views30d,0) END DESC,
                 CASE WHEN :sort='reference-desc' AND NOT q.stale THEN q.krw END DESC NULLS LAST,
                 CASE WHEN :sort='price-asc' THEN price END ASC NULLS LAST,
                 CASE WHEN :sort='price-desc' THEN price END DESC NULLS LAST,
                 CASE WHEN :sort='set-order' THEN set_name END,
                 CASE WHEN :sort='set-order' THEN substring(card_number from '^[^0-9]*') END,
                 CASE WHEN :sort='set-order' THEN cast(substring(card_number from '[0-9]+') as numeric) END,
                 CASE WHEN :sort='set-order' THEN card_number END,
                 relevance, CASE WHEN :sort='name' THEN coalesce(name_ko,name) END, name, artwork IS NULL,
                 cast(substring(card_number from '[0-9]+') as numeric),card_number,id
        LIMIT :size OFFSET :offset) slice
        ) page LEFT JOIN LATERAL (SELECT * FROM raw_reference_quotes WHERE target_id=page.printing OFFSET 0) q ON true ORDER BY page.original_row
        """;

    public Result find(List<UUID> sets, GameCode game,String query,String rarity,CardLanguage language,String prefix,
                       VersionType kind,boolean listed,Long minimum,Long maximum,String sort,int page,int size,CardCondition condition,
                       String color,Integer cost,String cardType) {
        if (page<0 || size<1 || size>100 || minimum!=null && maximum!=null && minimum>maximum)
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,"검색 범위를 확인해 주세요.");
        if (sort!=null && !List.of("","name","set-order","popular","price-asc","price-desc","reference-desc").contains(sort))
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,"지원하지 않는 카드 정렬입니다.");
        Map<String,Object> args=new HashMap<>();
        args.put("allSets",sets.isEmpty());
        args.put("sets",sets.isEmpty()?List.of(new UUID(0,0)):sets);
        args.put("game",game==null?"":game.name());
        args.put("lang",language==null?"":language.name());
        args.put("prefix",prefix);
        args.put("kind",kind==null?"":kind.name());
        args.put("rarity",rarity);
        args.put("condition",condition==null?-1:condition.ordinal());
        args.put("listed",listed || condition!=null || minimum!=null || maximum!=null);
        args.put("color",Objects.toString(color,"").strip().toUpperCase(Locale.ROOT));
        args.put("cost",cost==null?-1:cost);
        args.put("type",Objects.toString(cardType,"").strip().toUpperCase(Locale.ROOT));
        args.put("byPrice",condition!=null || listed || minimum!=null || maximum!=null || "price-asc".equals(sort) || "price-desc".equals(sort));
        args.put("minPrice",minimum==null?-1L:minimum);
        args.put("maxPrice",maximum==null?-1L:maximum);
        if (query.contains(" ")) query=query.replaceAll("(?<=\\d)/\\d+(?=\\s|$)","");
        args.put("q",query);
        args.put("pokemon",CatalogNames.search("POKEMON",query));
        args.put("onepiece",CatalogNames.search("ONE_PIECE",query));
        args.put("sort",Objects.toString(sort,""));
        args.put("offset",(long)page*size);
        args.put("size",size);
        List<Row> rows=db.query(SEARCH+ORDER,args,(rs,i) -> new Row(rs.getObject("id",UUID.class),
                rs.getObject("printing",UUID.class), rs.getObject("price",Long.class),rs.getLong("total"),
                rs.getObject("target_id")==null?null:prices.quote(rs),rs.getString("op_colors"),rs.getObject("op_cost",Integer.class),rs.getString("op_type"),
                rs.getLong("views7d"),rs.getLong("views30d"),rs.getLong("watches30d")));
        long total=rows.isEmpty() ? (page==0 ? 0L : db.queryForObject(SEARCH+"SELECT count(*) FROM chosen",args,Long.class))
                : rows.getFirst().count();
        return new Result(rows,total);
    }

    public Map<UUID,List<CatalogView.OtherAsk>> otherAsks(List<UUID> cards, CardCondition condition, Long low, Long high) {
        Map<UUID,List<CatalogView.OtherAsk>> result=new HashMap<>();
        if (cards.isEmpty()) return result;
        db.query("""
            select a.card_id, v.id, v.language, min(l.price), count(*)
            from card_variants a join card_variants v on v.id=a.id or v.english_variant_id=a.id
            join available_listings l on l.card_variant_id=v.id
            where a.card_id in (:cards) and (:rank<0 or raw_condition_rank(l.card_condition)<=:rank)
              and l.price between :low and :high
            group by a.card_id,v.id,v.language order by min(l.price),v.id
            """, Map.of("cards",cards,"rank",condition==null?-1:condition.ordinal(),
              "low",low==null?0L:low,"high",high==null?Long.MAX_VALUE:high), rs -> {
            result.computeIfAbsent(rs.getObject(1,UUID.class),unused->new ArrayList<>())
                    .add(new CatalogView.OtherAsk(rs.getObject(2,UUID.class),CardLanguage.valueOf(rs.getString(3)),rs.getLong(4),rs.getLong(5)));
        });
        return result;
    }
}
