package com.kant.cardhub.catalog.sync;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Repository
public class TcgdexCatalogStore {
    private static final String SOURCE = "TCGDEX";
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final com.kant.cardhub.market.reference.ReferencePriceStore prices;

    public TcgdexCatalogStore(JdbcTemplate jdbc, ObjectMapper mapper, Clock clock, com.kant.cardhub.market.reference.ReferencePriceStore prices) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
        this.prices = prices;
    }

    public enum Kind { DISCOVERY, SET, CARD }
    public record Task(Kind kind, String language, String id, int failures) {}
    public record Outcome(int imported, int reviews) {}

    public Task nextTask() {
        Boolean blocked = jdbc.queryForObject("SELECT next_request_at > ? FROM tcgdex_control WHERE id = 1", Boolean.class, now());
        if (Boolean.TRUE.equals(blocked)) return null;
        // A user preparing a card should not wait for the entire set index to finish.
        List<Task> due = jdbc.query("""
                SELECT c.language, c.source_id, c.failures FROM tcgdex_cards c
                 JOIN tcgdex_sets s ON s.language = c.language AND s.source_id = c.set_source_id
                 WHERE s.is_digital = false AND c.requested = true AND c.next_fetch_at <= ?
                 ORDER BY c.next_fetch_at, c.language, c.source_id LIMIT 1
                """, (rs, n) -> new Task(Kind.CARD, rs.getString(1), rs.getString(2), rs.getInt(3)), now());
        if (!due.isEmpty()) return due.getFirst();
        due = jdbc.query("""
                SELECT language, failures FROM tcgdex_discovery WHERE next_scan_at <= ?
                 ORDER BY next_scan_at, language LIMIT 1
                """, (rs, n) -> new Task(Kind.DISCOVERY, rs.getString(1), "", rs.getInt(2)), now());
        if (!due.isEmpty()) return due.getFirst();
        due = jdbc.query("""
                SELECT language, source_id, failures FROM tcgdex_sets
                 WHERE is_digital = false AND next_scan_at <= ? ORDER BY next_scan_at, language, source_id LIMIT 1
                """, (rs, n) -> new Task(Kind.SET, rs.getString(1), rs.getString(2), rs.getInt(3)), now());
        if (!due.isEmpty()) return due.getFirst();
        // Seed a bounded sample only after indexing. User-requested detail work always comes first.
        jdbc.update("""
                WITH sample AS (
                  SELECT c.card_id FROM tcgdex_cards c JOIN tcgdex_sets s ON s.language=c.language AND s.source_id=c.set_source_id
                  LEFT JOIN catalog_interest i ON i.card_id=c.card_id
                  WHERE c.language='EN' AND NOT s.is_digital AND c.card_id IS NOT NULL
                    AND EXISTS(SELECT 1 FROM tcgdex_control WHERE NOT pilot_started)
                  ORDER BY i.viewed_at DESC NULLS LAST, c.source_id LIMIT 50
                ), started AS (
                  UPDATE tcgdex_control SET pilot_started=true WHERE NOT pilot_started AND (SELECT count(*) FROM sample)=50 RETURNING id
                )
                UPDATE tcgdex_cards SET price_priority=true WHERE EXISTS(SELECT 1 FROM started) AND card_id IN (SELECT card_id FROM sample)
                """);
        due = jdbc.query("""
                SELECT c.language, c.source_id, c.failures FROM tcgdex_cards c
                 JOIN tcgdex_sets s ON s.language = c.language AND s.source_id = c.set_source_id
                 WHERE s.is_digital = false AND c.next_fetch_at <= ? AND (
                    c.requested = true OR c.price_priority
                    OR EXISTS(SELECT 1 FROM catalog_interest ci WHERE ci.card_id=c.card_id AND ci.viewed_at >= CURRENT_TIMESTAMP-interval '7 days')
                    OR EXISTS(SELECT 1 FROM card_variants v JOIN listings l ON l.card_variant_id=v.id WHERE v.card_id=c.card_id AND l.status='ACTIVE' AND l.moderation_status='CLEAR')
                    OR EXISTS(SELECT 1 FROM card_variants v JOIN favorites f ON f.card_variant_id=v.id WHERE v.card_id=c.card_id))
                 ORDER BY c.price_priority DESC,c.details_fetched_at IS NULL,c.next_fetch_at,c.language,c.source_id LIMIT 1
                """, (rs, n) -> new Task(Kind.CARD, rs.getString(1), rs.getString(2), rs.getInt(3)), now());
        if (!due.isEmpty()) return due.getFirst();
        // Throttle cold reads independently of explicit preparation, even for large batches.
        due=jdbc.query("""
                SELECT c.language,c.source_id,c.failures FROM tcgdex_cards c
                JOIN tcgdex_sets s ON s.language=c.language AND s.source_id=c.set_source_id
                JOIN tcgdex_control t ON t.pilot_started AND t.backfill_after<=?
                WHERE NOT s.is_digital AND c.card_id IS NOT NULL AND c.next_fetch_at<=?
                  AND (c.details_fetched_at IS NULL OR EXISTS (
                    SELECT 1 FROM cards x WHERE x.id=c.card_id AND (x.rarity IS NULL OR x.category IS NULL OR x.detail_status='REVIEW')))
                ORDER BY c.next_fetch_at,c.language,c.source_id LIMIT 1
                """,(rs,n)->new Task(Kind.CARD,rs.getString(1),rs.getString(2),rs.getInt(3)),now(),now());
        if(due.isEmpty()) return null;
        jdbc.update("UPDATE tcgdex_control SET backfill_after=? WHERE id=1",future(Duration.ofSeconds(10)));
        return due.getFirst();
    }

    public UUID startRun() {
        UUID run = UUID.randomUUID();
        jdbc.update("INSERT INTO catalog_sync_runs(id, source, started_at, status) VALUES (?, ?, ?, 'RUNNING')", run, SOURCE, now());
        return run;
    }

    public void finishRun(UUID run, int fetched, int imported, int reviews, int failures, String error) {
        jdbc.update("""
                UPDATE catalog_sync_runs SET finished_at = ?, status = ?, fetched_count = ?, imported_count = ?,
                    review_count = ?, error = ? WHERE id = ?
                """, now(), failures > 0 ? "FAILED" : reviews > 0 ? "REVIEW" : "SUCCEEDED",
                fetched, imported, reviews, truncate(error, 4000), run);
    }

    @Transactional
    public Outcome applyDiscovery(UUID run, String language, JsonNode sets) {
        if (!sets.isArray() || sets.isEmpty()) throw new IllegalArgumentException("Empty set list");
        int valid = 0, reviews = 0;
        Set<String> seen = new HashSet<>();
        for (JsonNode entry : sets) {
            String id = TcgdexClient.text(entry, "id");
            String name = TcgdexClient.text(entry, "name");
            if (!valid(id, 200) || !valid(name, 150) || !seen.add(id)) {
                review(run, language + ":set:" + id, "Invalid or duplicate set identity", entry.toString());
                reviews++;
                continue;
            }
            jdbc.update("""
                    INSERT INTO tcgdex_sets(language, source_id, name, next_scan_at) VALUES (?, ?, ?, ?)
                    ON CONFLICT (language, source_id) DO UPDATE SET name = EXCLUDED.name,
                      next_scan_at = CASE WHEN tcgdex_sets.name <> EXCLUDED.name
                        THEN LEAST(tcgdex_sets.next_scan_at, EXCLUDED.next_scan_at) ELSE tcgdex_sets.next_scan_at END
                    """, language, id, name, now());
            valid++;
        }
        if (valid == 0) throw new IllegalArgumentException("No valid sets in source list");
        jdbc.update("UPDATE tcgdex_discovery SET next_scan_at = ?, failures = 0, last_error = NULL WHERE language = ?",
                future(Duration.ofDays(1)), language);
        return new Outcome(0, reviews);
    }

    @Transactional
    public Outcome applySet(UUID run, String language, String setId, JsonNode set) {
        if (!setId.equals(TcgdexClient.text(set, "id"))) throw new IllegalArgumentException("Set ID mismatch");
        String serie = TcgdexClient.text(set.path("serie"), "id");
        if (serie == null) throw new IllegalArgumentException("Set has no series; cannot determine whether it is digital");
        if (serie.equalsIgnoreCase("tcgp")) {
            jdbc.update("UPDATE tcgdex_sets SET is_digital = true, next_scan_at = ?, failures = 0, last_error = NULL WHERE language = ? AND source_id = ?",
                    future(Duration.ofDays(1)), language, setId);
            return new Outcome(0, 0);
        }
        JsonNode cards = set.get("cards");
        if (cards!=null && cards.isArray() && cards.isEmpty() && Set.of("wp","jumbo","sp").contains(setId)) {
            jdbc.update("update tcgdex_sets set next_scan_at=?,failures=0,last_error=null where language=? and source_id=?",
                    future(Duration.ofDays(30)),language,setId);
            return new Outcome(0,0);
        }
        if (cards == null || !cards.isArray() || cards.isEmpty()) throw new IllegalArgumentException("Empty or invalid set card list");
        String name = TcgdexClient.text(set, "name");
        if (!valid(name, 150)) throw new IllegalArgumentException("Invalid set name");
        UUID setUuid = ensureSet(run, language, setId, name, set);
        if (setUuid == null) {
            jdbc.update("UPDATE tcgdex_sets SET next_scan_at = ?, failures = 0, last_error = NULL WHERE language = ? AND source_id = ?",
                    future(Duration.ofDays(30)), language, setId);
            return new Outcome(0, 1);
        }
        Map<String, JsonNode> unique = new LinkedHashMap<>();
        Set<String> conflicts = new HashSet<>();
        int reviews = 0;
        for (JsonNode entry : cards) {
            String id = TcgdexClient.text(entry, "id");
            String local = TcgdexClient.text(entry, "localId");
            String cardName = TcgdexClient.text(entry, "name");
            if (!valid(id, 200) || !valid(local, 50) || !valid(cardName, 200)) {
                review(run, language + ":" + id, "Invalid card brief identity", entry.toString());
                reviews++;
                continue;
            }
            JsonNode previous = unique.putIfAbsent(id, entry);
            if (previous != null && !previous.equals(entry)) conflicts.add(id);
        }
        for (String conflict : conflicts) {
            review(run, language + ":" + conflict, "Conflicting card briefs have the same ID", unique.remove(conflict).toString());
            reviews++;
        }
        for (Map.Entry<String, JsonNode> entry : unique.entrySet()) {
            String id = entry.getKey();
            JsonNode brief = entry.getValue();
            List<String> priorSets = jdbc.queryForList("SELECT set_source_id FROM tcgdex_cards WHERE language = ? AND source_id = ?", String.class, language, id);
            if (!priorSets.isEmpty() && !priorSets.getFirst().equals(setId)) {
                review(run, language + ":" + id, "Card ID appears in multiple sets", brief.toString());
                reviews++;
                continue;
            }
            String hash = hash(Objects.toString(TcgdexClient.text(brief, "localId"), "") + "\n"
                    + Objects.toString(TcgdexClient.text(brief, "name"), "") + "\n"
                    + Objects.toString(TcgdexClient.text(brief, "image"), ""));
            jdbc.update("""
                    INSERT INTO tcgdex_cards(language, source_id, set_source_id, brief_hash, next_fetch_at)
                    VALUES (?, ?, ?, ?, ?) ON CONFLICT (language, source_id) DO UPDATE SET
                      next_fetch_at = CASE WHEN tcgdex_cards.brief_hash <> EXCLUDED.brief_hash
                        THEN LEAST(tcgdex_cards.next_fetch_at, EXCLUDED.next_fetch_at) ELSE tcgdex_cards.next_fetch_at END,
                      requested = tcgdex_cards.requested OR (tcgdex_cards.details_fetched_at IS NOT NULL AND tcgdex_cards.brief_hash <> EXCLUDED.brief_hash),
                      brief_hash = EXCLUDED.brief_hash
                    """, language, id, setId, hash, now());
            UUID indexedCard = jdbc.queryForObject("SELECT card_id FROM tcgdex_cards WHERE language=? AND source_id=?", UUID.class, language, id);
            if (indexedCard == null) {
                String local = TcgdexClient.text(brief,"localId");
                Integer occupied = jdbc.queryForObject("SELECT count(*) FROM cards WHERE card_set_id=? AND card_number=?",Integer.class,setUuid,local);
                if (occupied != null && occupied > 0 || hasPossibleLegacyMatch(setUuid,setId,local)) {
                    review(run,language+":"+id,"Possible existing unmanaged card; manual review required",brief.toString());
                    reviews++;
                    continue;
                }
                indexedCard = UUID.randomUUID();
                String image = galleryImage(language,setId,local,TcgdexClient.text(brief,"image"));
                if (image != null && image.length()>990) image=null;
                jdbc.update("INSERT INTO cards(id,card_set_id,name,name_en,name_ja,card_number,name_ko,detail_status,image_url,thumbnail_url,created_at,updated_at,rarity) VALUES(?,?,?,?,?,?,?,'INDEXED',?,?,?,?,?)",
                    indexedCard,setUuid,TcgdexClient.text(brief,"name"),language.equals("EN")?TcgdexClient.text(brief,"name"):null,
                    language.equals("JA")?TcgdexClient.text(brief,"name"):null,local,CatalogNames.pokemon(language,setId,local,id,TcgdexClient.text(brief,"name")),image==null?null:image+"/high.webp",image==null?null:image+"/low.webp",now(),now(),CatalogNames.rarity(language,id));
                jdbc.update("UPDATE tcgdex_cards SET card_id=? WHERE language=? AND source_id=?",indexedCard,language,id);
            }
        }
        if (unique.isEmpty() && reviews == 0) throw new IllegalArgumentException("No usable card briefs");
        jdbc.update("UPDATE tcgdex_sets SET next_scan_at = ?, failures = 0, last_error = NULL WHERE language = ? AND source_id = ?",
                future(Duration.ofDays(1)), language, setId);
        return new Outcome(0, reviews);
    }

    private UUID ensureSet(UUID run, String language, String setId, String name, JsonNode set) {
        UUID current = jdbc.queryForObject("SELECT card_set_id FROM tcgdex_sets WHERE language = ? AND source_id = ?", UUID.class, language, setId);
        if (current != null) return current;
        UUID game = jdbc.queryForObject("SELECT id FROM card_games WHERE code = 'POKEMON'", UUID.class);
        String code = "TCGDEX:" + language + ":" + setId;
        if (code.length() > 50) code = "TCGDEX:" + language + ":" + hash(setId).substring(0, 32);
        Integer count = jdbc.queryForObject("SELECT count(*) FROM card_sets WHERE game_id = ? AND code = ?", Integer.class, game, code);
        if (count != null && count > 0) {
            review(run, language + ":set:" + setId, "Set code already belongs to an unmanaged set", set.toString());
            return null;
        }
        UUID id = UUID.randomUUID();
        Date release = null;
        String rawDate = TcgdexClient.text(set, "releaseDate");
        if (rawDate != null) {
            try { release = Date.valueOf(LocalDate.parse(rawDate)); }
            catch (DateTimeParseException ignored) { /* Source date is optional. */ }
        }
        jdbc.update("INSERT INTO card_sets(id, game_id, name, code, released_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, game, name, code, release, now(), now());
        jdbc.update("UPDATE tcgdex_sets SET card_set_id = ? WHERE language = ? AND source_id = ?", id, language, setId);
        return id;
    }

    @Transactional
    public Outcome applyCard(UUID run, String language, String id, JsonNode detail) {
        String name = TcgdexClient.text(detail, "name");
        String number = TcgdexClient.text(detail, "localId");
        String rarity = TcgdexClient.text(detail, "rarity");
        String image = TcgdexClient.text(detail, "image");
        if (!id.equals(TcgdexClient.text(detail, "id")) || !valid(name, 200) || !valid(number, 50)
                || (rarity != null && rarity.length() > 100) || (image != null && image.length() > 990)) {
            return quarantineCard(run, language, id, "Invalid card detail", detail, false);
        }
        var work = jdbc.queryForMap("""
                SELECT c.set_source_id, c.card_id, s.card_set_id
                  FROM tcgdex_cards c JOIN tcgdex_sets s ON s.language = c.language AND s.source_id = c.set_source_id
                 WHERE c.language = ? AND c.source_id = ?
                """, language, id);
        String expectedSet = (String) work.get("set_source_id");
        image=galleryImage(language,expectedSet,number,image);
        if ("none".equalsIgnoreCase(rarity)) rarity=null;
        if ("rare_holo".equalsIgnoreCase(rarity)||"rare holo".equalsIgnoreCase(rarity)) rarity="Holo Rare";
        if (rarity==null) rarity=CatalogNames.rarity(language,id);
        UUID set = (UUID) work.get("card_set_id");
        UUID card = (UUID) work.get("card_id");
        boolean firstImport = card == null;
        if (set == null || !expectedSet.equals(TcgdexClient.text(detail.path("set"), "id"))) {
            return quarantineCard(run, language, id, "Card set does not match source set", detail, true);
        }
        if (card != null) {
            List<Map<String, Object>> existing = jdbc.queryForList("SELECT card_set_id, card_number FROM cards WHERE id = ?", card);
            if (existing.isEmpty() || !set.equals(existing.getFirst().get("card_set_id"))
                    || !number.equals(existing.getFirst().get("card_number"))) {
                return quarantineCard(run, language, id, "Previously mapped card was moved or renumbered", detail, true);
            }
        } else {
            Integer duplicates = jdbc.queryForObject("SELECT count(*) FROM cards WHERE card_set_id = ? AND card_number = ?", Integer.class, set, number);
            if (duplicates != null && duplicates > 0 || hasPossibleLegacyMatch(set, expectedSet, number)) {
                return quarantineCard(run, language, id, "Possible existing unmanaged card; manual review required", detail, true);
            }
            card = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO cards(id, card_set_id, name, name_en, name_ja, card_number, rarity, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, card, set, name, language.equals("EN") ? name : null, language.equals("JA") ? name : null,
                    number, rarity, now(), now());
            jdbc.update("UPDATE tcgdex_cards SET card_id = ? WHERE language = ? AND source_id = ?", card, language, id);
        }
        if (language.equals("EN")) jdbc.update("UPDATE cards SET name = CASE WHEN name = name_en THEN ? ELSE name END, name_en = ?, rarity = COALESCE(?, rarity), updated_at = ? WHERE id = ?", name, name, rarity, now(), card);
        else jdbc.update("UPDATE cards SET name = CASE WHEN name = name_ja THEN ? ELSE name END, name_ja = ?, rarity = COALESCE(?, rarity), updated_at = ? WHERE id = ?", name, name, rarity, now(), card);
        String category=TcgdexClient.text(detail,"category");
        String energy=TcgdexClient.text(detail,"energyType");
        if ("Energy".equalsIgnoreCase(category) && energy==null && "EN".equals(language))
            energy=name.matches("(?i)(Basic )?(Grass|Fire|Water|Lightning|Psychic|Fighting|Darkness|Metal|Fairy) Energy")?"Basic":"Special";
        String localized=CatalogNames.pokemon(language,expectedSet,number,id,name);
        if (localized==null && language.equals("EN"))
            localized=CatalogNames.verifiedEnglishName(name,TcgdexClient.text(detail,"illustrator"));
        jdbc.update("update cards set category=coalesce(?,category),energy_type=?,name_ko=coalesce(name_ko,?) where id=?",
                valid(category,24)?category:null,valid(energy,16)?energy:null,localized,card);
        ObjectNode attributes = mapper.createObjectNode();
        for (String field : List.of("id","localId","name","set","image","rarity","variants","updated","category","energyType","illustrator")) {
            if (detail.has(field)) attributes.set(field,detail.get(field));
        }
        List<Printing> printings = printings(detail);
        int reviews = 0;
        for (Printing p : printings) {
            String key=language+":"+id+":"+p.key();
            List<UUID> mapped=jdbc.queryForList("SELECT variant_id FROM catalog_source_variants WHERE source=? AND source_key=?",UUID.class,SOURCE,key);
            // A formerly generic finish must not be silently split into several sellable products.
            if (p.key().startsWith("variant:")) {
                if (!retireUnusedLegacy(language+":"+id+":"+p.finish(),card)){review(run,key,"Detailed printings conflict with a legacy generic finish",detail.toString());reviews++;continue;}
            }
            UUID variant;
            ObjectNode evidence=attributes.deepCopy();
            if(p.detail()!=null) {
                ObjectNode identity=mapper.createObjectNode();
                for(String f:List.of("variantId","type","size","stamp","stamps","foil","subtype","thirdParty"))if(p.detail().has(f))identity.set(f,p.detail().get(f));
                evidence.set("printing",identity);
            }
            if(mapped.isEmpty()) {
                variant=UUID.randomUUID();
                jdbc.update("""
                    INSERT INTO card_variants(id,card_id,language,version,rarity,image_url,version_type,print_type,is_listable,source_image_id,game_attributes,created_at,updated_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,variant,card,language,"TCGDEX:"+p.key(),rarity,image==null?null:image+"/high.webp",
                    p.finish().equals("UNKNOWN")?"UNKNOWN":"NORMAL",p.generated()?"UNKNOWN":p.finish(),p.listable(),id,evidence.toString(),now(),now());
                jdbc.update("INSERT INTO catalog_source_variants(source,source_key,variant_id,source_name) VALUES(?,?,?,?)",SOURCE,key,variant,name);
            } else {
                variant=mapped.getFirst();
                String oldAttributes=jdbc.queryForObject("SELECT game_attributes FROM card_variants WHERE id=?",String.class,variant);
                boolean wasGenerated=oldAttributes!=null && oldAttributes.contains("\"variantId\":\"generated\"");
                if (p.generated()!=wasGenerated && (p.generated() || wasGenerated)) {
                    review(run,key,"Generated printing changed identity",detail.toString());reviews++;continue;
                }
                UUID mappedCard=jdbc.queryForObject("SELECT card_id FROM card_variants WHERE id=?",UUID.class,variant);
                if(!card.equals(mappedCard)){review(run,key,"Mapped variant belongs to a different card",detail.toString());reviews++;continue;}
                jdbc.update("UPDATE card_variants SET rarity=COALESCE(?,rarity),image_url=COALESCE(?,image_url),game_attributes=?,source_image_id=?,updated_at=? WHERE id=?",
                    rarity,image==null?null:image+"/high.webp",evidence.toString(),id,now(),variant);
            }
            jdbc.update("UPDATE card_variants SET source_name=? WHERE id=?",name,variant);
            jdbc.update("DELETE FROM reference_prices WHERE variant_id=? AND provider IN ('CARDMARKET','TCGPLAYER')",variant);
            if(p.detail()!=null && !p.key().startsWith("variant:"))
                com.kant.cardhub.market.reference.ExternalPriceMapping.pokemon(prices,variant,language,p.detail(),p.finish(),p.uniqueProductFinish(),p.foilBucketUnambiguous());
        }
        if(printings.isEmpty()){review(run,language+":"+id,"No unambiguous printings in source response",detail.toString());reviews++;}
        jdbc.update("UPDATE cards SET detail_status=?,image_url=COALESCE(?,image_url),thumbnail_url=COALESCE(?,thumbnail_url) WHERE id=?",
            reviews==0?"READY":"REVIEW",image==null?null:image+"/high.webp",image==null?null:image+"/low.webp",card);
        jdbc.update("UPDATE tcgdex_cards SET next_fetch_at=?,details_fetched_at=?,requested=false,failures=0,last_error=NULL WHERE language=? AND source_id=?",
            future(Duration.ofDays(1)),now(),language,id);
        prices.checked(card);
        return new Outcome(1,reviews);
    }

    // Never move a customer's listing, favorite, grade or history to a newly split finish.
    private boolean retireUnusedLegacy(String key,UUID card) {
        var matches=jdbc.queryForList("""
            select v.id from catalog_source_variants m join card_variants v on v.id=m.variant_id
            where m.source='TCGDEX' and m.source_key=? for update of v
            """,UUID.class,key);
        if (matches.isEmpty()) return true;
        UUID v=matches.getFirst();
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
            select exists(select 1 from card_variants where id=? and card_id=? and not seller_declared)
             and not exists(select 1 from listings where card_variant_id=?)
             and not exists(select 1 from favorites where card_variant_id=?)
             and not exists(select 1 from price_alerts where card_variant_id=?)
             and not exists(select 1 from order_items where card_variant_id=? or english_variant_snapshot=?)
             and not exists(select 1 from trades where card_variant_id=?)
             and not exists(select 1 from market_price_stats where card_variant_id=?)
             and not exists(select 1 from card_variants where english_variant_id=? or official_variant_id=?)
             and not exists(select 1 from verified_reference_prices where variant_id=?)
             and not exists(select 1 from external_printings where variant_id=?)
             and not exists(select 1 from catalog_source_variants where variant_id=? and source_key<>?)
            """,Boolean.class,v,card,v,v,v,v,v,v,v,v,v,v,v,v,key))) return false;
        jdbc.update("delete from reference_prices where variant_id=?",v);
        jdbc.update("delete from catalog_source_variants where variant_id=? and source_key=?",v,key);
        jdbc.update("delete from card_variants where id=?",v);
        return true;
    }

    static String galleryImage(String language,String set,String number,String original) {
        if (original!=null || !"EN".equals(language) || set==null || number==null) return original;
        String code=set.toLowerCase(java.util.Locale.ROOT);
        if (!Set.of("swsh9tg","swsh10tg","swsh11tg","swsh12tg","swsh12.5gg","swsh4.5sv").contains(code)) return null;
        String prefix=code.substring(code.length()-2).toUpperCase(java.util.Locale.ROOT);
        String key=number.toUpperCase(java.util.Locale.ROOT);
        return key.matches(prefix+"[0-9]+") ? "https://assets.tcgdex.net/en/swsh/"+code.substring(0,code.length()-2)+"/"+key : null;
    }

    private record Printing(String key,String finish,boolean listable,JsonNode detail,boolean uniqueProductFinish,boolean foilBucketUnambiguous) {
        boolean generated() { return detail!=null && "generated".equalsIgnoreCase(detail.path("variantId").asText()); }
    }
    private List<Printing> printings(JsonNode detail) {
        List<Printing> result=new ArrayList<>();JsonNode detailed=detail.path("variants_detailed");
        if(detailed.isArray()&&!detailed.isEmpty()) {
            Map<String,Integer> counts=new java.util.HashMap<>();Map<String,Set<String>> products=new java.util.HashMap<>();
            for(JsonNode p:detailed){String f=finish(p.path("type").asText(""));counts.merge(f,1,Integer::sum);String product=p.path("thirdParty").path("cardmarket").asText("");products.computeIfAbsent(product,k->new HashSet<>()).add(f);}
            Set<String> seen=new HashSet<>();
            for(JsonNode p:detailed){
                String id=TcgdexClient.text(p,"variantId"),f=finish(p.path("type").asText(""));
                if(id==null||id.length()>70)continue;
                if(!seen.add(id))return List.of();
                boolean simple=counts.get(f)==1&&!p.hasNonNull("stamp")&&!p.hasNonNull("stamps")&&!p.hasNonNull("foil")&&!p.hasNonNull("subtype")&&(!p.has("size")||p.path("size").asText().equals("standard"));
                String product=p.path("thirdParty").path("cardmarket").asText("");
                result.add(new Printing(simple?f:"variant:"+id,f,!f.equals("UNKNOWN"),p,products.getOrDefault(product,Set.of()).size()==1,products.getOrDefault(product,Set.of()).stream().filter(v->!v.equals("NORMAL")).count()==1));
            }
        } else {
            JsonNode flags=detail.path("variants");
            boolean clear=flags.path("firstEdition").isBoolean()&&!flags.path("firstEdition").asBoolean();
            for(String field:List.of("normal","holo","reverse"))if(flags.path(field).asBoolean(false))result.add(new Printing(finish(field),finish(field),clear,null,false,false));
            if(result.isEmpty())result.add(new Printing("UNKNOWN","UNKNOWN",false,null,false,false));
        }
        return result;
    }
    private static String finish(String type){return switch(type){case "normal"->"NORMAL";case "holo"->"HOLO";case "reverse"->"REVERSE_HOLO";default->"UNKNOWN";};}

    private boolean hasPossibleLegacyMatch(UUID set, String sourceSet, String number) {
        Integer matches = jdbc.queryForObject("""
                SELECT count(*) FROM cards c JOIN card_sets s ON s.id = c.card_set_id
                 JOIN card_games g ON g.id = s.game_id
                 WHERE g.code = 'POKEMON' AND s.id <> ?
                   AND NOT EXISTS (SELECT 1 FROM tcgdex_sets t WHERE t.card_set_id = s.id)
                   AND regexp_replace(lower(s.code), '[^a-z0-9]', '', 'g') = regexp_replace(lower(?), '[^a-z0-9]', '', 'g')
                   AND regexp_replace(lower(split_part(c.card_number, '/', 1)), '^0+', '') = regexp_replace(lower(?), '^0+', '')
                """, Integer.class, set, sourceSet, number);
        return matches != null && matches > 0;
    }

    private Outcome quarantineCard(UUID run, String language, String id, String reason, JsonNode detail, boolean identityChanged) {
        review(run, language + ":" + id, reason, detail.toString());
        // Retain a good snapshot on malformed data, but block sales when the mapped identity changed.
        jdbc.update("""
            UPDATE cards SET detail_status='REVIEW'
            WHERE id=(SELECT card_id FROM tcgdex_cards WHERE language=? AND source_id=?)
              AND (detail_status<>'READY' OR ?)
            """,language,id,identityChanged);
        jdbc.update("UPDATE tcgdex_cards SET requested=false,next_fetch_at = ?, failures = 0, last_error = ? WHERE language = ? AND source_id = ?",
                future(Duration.ofDays(30)), reason, language, id);
        return new Outcome(0, 1);
    }

    public void failTask(Task task, Exception error) {
        long seconds = error instanceof TcgdexClient.RateLimitedException limited ? limited.retrySeconds()
                : Math.min(86400, 60L << Math.min(task.failures(), 10));
        Timestamp retry = future(Duration.ofSeconds(seconds));
        String message = truncate(error.getClass().getSimpleName() + ": " + error.getMessage(), 1000);
        if (error instanceof TcgdexClient.RateLimitedException) {
            jdbc.update("UPDATE tcgdex_control SET next_request_at = GREATEST(next_request_at, ?) WHERE id = 1", retry);
        }
        switch (task.kind()) {
            case DISCOVERY -> jdbc.update("UPDATE tcgdex_discovery SET next_scan_at = ?, failures = failures + 1, last_error = ? WHERE language = ?", retry, message, task.language());
            case SET -> jdbc.update("UPDATE tcgdex_sets SET next_scan_at = ?, failures = failures + 1, last_error = ? WHERE language = ? AND source_id = ?", retry, message, task.language(), task.id());
            case CARD -> jdbc.update("UPDATE tcgdex_cards SET next_fetch_at = ?, failures = failures + 1, last_error = ? WHERE language = ? AND source_id = ?", retry, message, task.language(), task.id());
        }
    }

    private void review(UUID run, String key, String reason, String payload) {
        jdbc.update("INSERT INTO catalog_sync_reviews(id, run_id, source_key, reason, payload) VALUES (?, ?, ?, ?, ?)", UUID.randomUUID(), run, key, reason, payload);
    }
    private Timestamp now() { return Timestamp.from(Instant.now(clock)); }
    private Timestamp future(Duration duration) { return Timestamp.from(Instant.now(clock).plus(duration)); }
    private static boolean valid(String s, int max) { return s != null && !s.isBlank() && s.length() <= max; }
    private static String truncate(String text, int max) { return text == null || text.length() <= max ? text : text.substring(0, max); }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
