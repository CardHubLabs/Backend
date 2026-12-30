package com.kant.cardhub.catalog.sync;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Repository
public class OnePieceCatalogStore {
    private static final String SOURCE = "OPTCG";
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final tools.jackson.databind.ObjectMapper mapper;
    private final com.kant.cardhub.market.reference.ReferencePriceStore prices;

    public OnePieceCatalogStore(JdbcTemplate jdbc, Clock clock, tools.jackson.databind.ObjectMapper mapper, com.kant.cardhub.market.reference.ReferencePriceStore prices) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.mapper = mapper; this.prices = prices;
    }

    public UUID start() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO catalog_sync_runs (id, source, started_at, status) VALUES (?, ?, ?, 'RUNNING')",
                id, SOURCE, now());
        return id;
    }

    public void fail(UUID run, Exception error) {
        String message = error.getClass().getSimpleName() + ": " + error.getMessage();
        jdbc.update("UPDATE catalog_sync_runs SET status = 'FAILED', finished_at = ?, error = ? WHERE id = ?",
                now(), message.substring(0, Math.min(4000, message.length())), run);
    }

    public boolean hasCompletedRun() {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM catalog_sync_runs WHERE source = ? AND includes_prices AND status IN ('SUCCEEDED', 'REVIEW')", Integer.class, SOURCE);
        return count != null && count > 0;
    }

    /** All changes and review records commit together; failures leave the previous catalog intact. */
    @Transactional
    public int apply(UUID run, OnePieceSourceClient.Snapshot snapshot, OnePieceSnapshot.Prepared prepared) {
        if (prepared.printings().isEmpty()) throw new IllegalStateException("No unambiguous printings in snapshot");
        UUID game = jdbc.queryForObject("SELECT id FROM card_games WHERE code = 'ONE_PIECE'", UUID.class);
        Timestamp now = now();
        int reviewCount = prepared.reviews().size();
        for (var review : prepared.reviews()) review(run, review.key(), review.reason(), review.payload());
        int imported = 0;
        Set<String> updatedCards = new HashSet<>();
        for (var p : prepared.printings()) {
            List<Existing> existing = jdbc.query("""
                    SELECT m.variant_id, m.source_name, v.card_id, c.card_number, s.code,
                           EXISTS(SELECT FROM printing_reviews r WHERE r.variant_id=v.id AND r.problem<>'UNLIMITED_ART')
                    FROM catalog_source_variants m JOIN card_variants v ON v.id = m.variant_id
                    JOIN cards c ON c.id = v.card_id JOIN card_sets s ON s.id = c.card_set_id
                    WHERE m.source = ? AND m.source_key = ?
                    """, (rs, row) -> new Existing(rs.getObject(1, UUID.class), rs.getString(2),
                    rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5),rs.getBoolean(6)), SOURCE, p.key());
            if (!existing.isEmpty() && existing.getFirst().locked()) continue;
            if ("OP09-093".equals(p.number()) && java.util.Set.of("OP09-093_p4","OP09-093_p5").contains(p.imageId())) {
                review(run,p.key(),"Unverified Gold/Silver artwork and price",p.payload());
                reviewCount++;
                continue;
            }
            if (!existing.isEmpty() && !existing.getFirst().name().equals(p.name())) {
                review(run, p.key(), "Previously seen source identifier now has a different name", p.payload());
                reviewCount++;
                continue;
            }
            if (!existing.isEmpty() && (!java.util.Objects.equals(existing.getFirst().number(), p.number())
                    || !existing.getFirst().setCode().equals(p.setCode()))) {
                review(run, p.key(), "Existing variant was moved to a different card or set", p.payload());
                reviewCount++;
                continue;
            }
            jdbc.update("""
                    INSERT INTO card_sets(id, game_id, name, code, released_at, created_at, updated_at)
                    VALUES (?, ?, ?, ?, (select released_at from optcg_release_dates where code=upper(?)), ?, ?)
                    ON CONFLICT (game_id, code) DO NOTHING
                    """, UUID.randomUUID(), game, p.setName(), p.setCode(), p.setCode(), now, now);
            UUID set = jdbc.queryForObject("SELECT id FROM card_sets WHERE game_id = ? AND code = ?", UUID.class, game, p.setCode());
            UUID card;
            if (p.number() == null) {
                card = existing.isEmpty() ? UUID.randomUUID() : existing.getFirst().card();
                if (existing.isEmpty()) jdbc.update("""
                        INSERT INTO cards(id, card_set_id, name, name_en, card_number, rarity, created_at, updated_at)
                        VALUES (?, ?, ?, ?, NULL, ?, ?, ?)
                        """, card, set, p.name(), p.name(), p.rarity(), now, now);
            } else {
                jdbc.update("""
                        INSERT INTO cards(id, card_set_id, name, name_en, card_number, rarity, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (card_set_id, card_number) DO NOTHING
                        """, UUID.randomUUID(), set, p.name(), p.name(), p.number(), p.rarity(), now, now);
                card = jdbc.queryForObject("SELECT id FROM cards WHERE card_set_id = ? AND card_number = ?", UUID.class, set, p.number());
            }
            if (updatedCards.add(card.toString())) {
                jdbc.update("UPDATE cards SET name_en = ?, name_ko=COALESCE(name_ko,?), rarity = ?, updated_at = ? WHERE id = ?",
                        p.name(), CatalogNames.onePiece(p.number()), p.rarity(), now, card);
            }
            UUID quoteVariant;
            if (existing.isEmpty()) {
                UUID variant = UUID.randomUUID();
                quoteVariant = variant;
                String version = "OPTCG:" + hash(p.key());
                jdbc.update("""
                        INSERT INTO card_variants(id, card_id, language, version, rarity, image_url, version_type,
                            print_type, is_listable, source_image_id, effect, game_attributes, created_at, updated_at)
                        VALUES (?, ?, 'EN', ?, ?, ?, ?, ?, TRUE, ?, ?, ?, ?, ?)
                        """, variant, card, version, p.rarity(), p.image(), p.versionType(), p.printType(),
                        p.imageId(), p.effect(), p.attributes(), now, now);
                jdbc.update("INSERT INTO catalog_source_variants(source, source_key, variant_id, source_name) VALUES (?, ?, ?, ?)",
                        SOURCE, p.key(), variant, p.name());
            } else {
                UUID variant = existing.getFirst().variant();
                quoteVariant = variant;
                // Administrative fields, language, version and UUID are intentionally not changed.
                jdbc.update("""
                        UPDATE card_variants SET rarity = ?, image_url = COALESCE(?, image_url), source_image_id = ?, effect = COALESCE(?, effect),
                            game_attributes = ?, updated_at = ? WHERE id = ?
                        """, p.rarity(), p.image(), p.imageId(), p.effect(), p.attributes(), now, variant);
            }
            jdbc.update("UPDATE card_variants SET source_name=? WHERE id=? AND source_name IS DISTINCT FROM ?",
                    p.name(), quoteVariant, p.name());
            jdbc.update("UPDATE cards SET detail_status='READY', image_url=COALESCE(?,image_url),thumbnail_url=COALESCE(?,thumbnail_url) WHERE id=?",p.image(),p.image(),card);
            // Every English printing already arrived in this snapshot. Do not wait for a second visit.
            var original=mapper.readTree(p.payload());
            prices.attempted("OPTCG");
            var amount=com.kant.cardhub.market.reference.ExternalPriceMapping.decimal(original.get("market_price"));
            if (amount!=null && amount.signum()>0 && "en".equalsIgnoreCase(original.path("language").asText("en"))) {
                prices.put(quoteVariant,"OPTCG","USD","MARKET",p.key(),amount,
                        com.kant.cardhub.market.reference.ExternalPriceMapping.onePieceDate(original.get("date_scraped")),"*","EN");
            } else {
                jdbc.update("DELETE FROM reference_prices WHERE variant_id=? AND provider='OPTCG'",quoteVariant);
            }
            prices.checked(card);
            imported++;
        }
        jdbc.update("""
                UPDATE catalog_sync_runs SET status = ?, finished_at = ?, fetched_count = ?, imported_count = ?,
                    review_count = ?, error = ?, includes_prices=true WHERE id = ?
                """, reviewCount == 0 ? "SUCCEEDED" : "REVIEW", now(), snapshot.rows().size(), imported,
                reviewCount, "Discovered " + snapshot.sets() + " sets and " + snapshot.decks() + " starter decks; source completeness and freshness are not guaranteed.", run);
        return imported;
    }

    private void review(UUID run, String key, String reason, String payload) {
        jdbc.update("INSERT INTO catalog_sync_reviews(id, run_id, source_key, reason, payload) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID(), run, key, reason, payload);
    }
    private Timestamp now() { return Timestamp.from(Instant.now(clock)); }
    private static String hash(String key) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private record Existing(UUID variant, String name, UUID card, String number, String setCode,boolean locked) {}
}
