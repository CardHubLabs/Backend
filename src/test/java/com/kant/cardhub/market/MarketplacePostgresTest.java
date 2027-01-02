package com.kant.cardhub.market;

import com.kant.cardhub.catalog.application.*;
import com.kant.cardhub.catalog.domain.CardLanguage;
import com.kant.cardhub.catalog.domain.GameCode;
import com.kant.cardhub.catalog.domain.PrintType;
import com.kant.cardhub.catalog.domain.VersionType;
import com.kant.cardhub.catalog.sync.*;
import com.kant.cardhub.listing.api.ListingController;
import com.kant.cardhub.listing.domain.*;
import com.kant.cardhub.listing.infrastructure.ListingRepository;
import com.kant.cardhub.market.application.MarketSegments;
import com.kant.cardhub.market.application.PublicMarketRead;
import com.kant.cardhub.market.api.MarketController;
import com.kant.cardhub.market.reference.*;
import com.kant.cardhub.order.domain.*;
import com.kant.cardhub.order.application.OrderApplicationService;
import com.kant.cardhub.order.application.port.TradeCreationPort;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import com.kant.cardhub.trade.application.TradeApplicationService;
import com.kant.cardhub.trade.domain.Trade;
import com.kant.cardhub.trade.infrastructure.TradeRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.*;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties="cardhub.marketplace.test-context=true")
@ActiveProfiles("postgres-test")
@Testcontainers(disabledWithoutDocker=true)
class MarketplacePostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES=new PostgreSQLContainer("postgres:16-alpine")
        .withDatabaseName("cardhub").withUsername("cardhub").withPassword("cardhub")
        .waitingFor(new WaitAllStrategy().withStrategy(Wait.forListeningPort()).withStrategy(Wait.forLogMessage(".*database system is ready to accept connections.*\\s",2)));
    @Autowired JdbcTemplate jdbc; @Autowired ObjectMapper mapper; @Autowired TcgdexCatalogStore store;
    @Autowired CatalogService catalog; @Autowired CatalogPreparation preparation; @Autowired MarketSegments segments;
    @Autowired MarketController market; @Autowired ReferencePriceStore prices;
    @Autowired ListingController listingApi;
    @Autowired jakarta.persistence.EntityManager entityManager;
    @Autowired PublicMarketRead publicMarket;
    @Autowired TcgdexClient client;
    @Autowired OnePieceCatalogStore onePiece;
    @Autowired ListingRepository listings; @Autowired OrderRepository orders; @Autowired TradeRepository trades;
    @Autowired OrderApplicationService orderService; @Autowired TradeApplicationService tradeService;
    private static final UUID VARIANT=UUID.fromString("40000000-0000-0000-0000-000000000001");

    @Test
    void catalogFiltersAndReturnsGameAndSetWithoutRequiringAPreparedVariant() {
        var page = catalog.cards(null, GameCode.POKEMON, "4/102", null, null, false, 0, 1);
        assertThat(page.items()).singleElement().satisfies(card -> {
            assertThat(card.name()).isEqualTo("Charizard");
            assertThat(card.gameCode()).isEqualTo(GameCode.POKEMON);
            assertThat(card.setName()).isEqualTo("Base Set");
        });
        assertThat(catalog.cards(null, GameCode.ONE_PIECE, "4/102", null, null, false, 0, 1).items()).isEmpty();
        assertThat(catalog.cards(null, null, "%", null, null, false, 0, 1).items()).isEmpty();
    }

    @Test
    @Transactional
    void catalogPriceRangeFiltersBeforeSelectingTheLowestPublicAsk() {
        jdbc.update("UPDATE listings SET status = 'HIDDEN' WHERE card_variant_id = ? AND status = 'ACTIVE'", VARIANT);
        UUID seller = user();
        Instant now = Instant.now();
        var hidden = Listing.create(seller, VARIANT, CardCondition.NEAR_MINT, null, null, 1000, 0, now);
        hidden.hide(seller, now);
        listings.saveAllAndFlush(List.of(hidden,
                Listing.create(seller, VARIANT, CardCondition.NEAR_MINT, null, null, 2500, 0, now),
                Listing.create(seller, VARIANT, CardCondition.NEAR_MINT, null, null, 5000, 0, now)));

        var matching = catalog.cards(null, GameCode.POKEMON, "4/102", null, null, true, 2000L, 3000L, "price-asc", 0, 1);
        assertThat(matching.items()).singleElement().satisfies(card -> assertThat(card.activeLowestAsk()).isEqualTo(2500L));
        var aboveLowest = catalog.cards(null, GameCode.POKEMON, "4/102", null, null, true, 4000L, 6000L, "price-desc", 0, 1);
        assertThat(aboveLowest.items()).singleElement().satisfies(card -> {
            assertThat(card.activeLowestAsk()).isEqualTo(5000L);
            assertThat(card.activeAsks()).extracting("price").containsOnly(5000L);
        });
    }

    @Test
    @Transactional
    void aPackGroupsEditionsAndPricesOnlyPublicListingsForTheChosenEdition() {
        UUID seller = user();
        UUID buyer = user();
        UUID game = UUID.fromString("10000000-0000-0000-0000-000000000001");
        var enSet = catalog.createSet(seller, game, "151", "TCGDEX:EN:sv03.5", null);
        var jaSet = catalog.createSet(seller, game, "ポケモンカード151", "TCGDEX:JA:SV2a", null);
        var enCard = catalog.createCard(seller, enSet.id(), "Pikachu", "025", null, "Pikachu", null, "C");
        var jaCard = catalog.createCard(seller, jaSet.id(), "ピカチュウ", "025", null, null, "ピカチュウ", "C");
        var indexed = catalog.createCard(seller, jaSet.id(), "コダック", "054", null, null, "コダック", "C");

        var english = catalog.createVariant(seller, enCard.id(), "EN", "NORMAL", "C", null,
                VersionType.NORMAL, PrintType.NORMAL, true);
        var japanese = catalog.createVariant(seller, jaCard.id(), "JA", "NORMAL", "C", null,
                VersionType.NORMAL, PrintType.NORMAL, true);
        Instant now = Instant.now();
        var hidden = Listing.create(seller, japanese.id(), CardCondition.NEAR_MINT, null, null, 800, 0, now);
        hidden.hide(seller, now);
        var blocked = Listing.create(seller, japanese.id(), CardCondition.NEAR_MINT, null, null, 900, 0, now);
        blocked.block(seller, "Test fixture", now);
        var reserved = listings.saveAndFlush(Listing.create(seller, japanese.id(), CardCondition.NEAR_MINT,
                null, null, 1000, 0, now));
        orderService.createSingle(buyer, reserved.getId(), null, "Seoul test shipping address");
        listings.saveAllAndFlush(List.of(hidden, blocked,
                Listing.create(seller, japanese.id(), CardCondition.NEAR_MINT, null, null, 2500, 0, now),
                Listing.create(seller, japanese.id(), CardCondition.LIGHT_PLAYED, null, null, 3000, 0, now),
                Listing.create(seller, english.id(), CardCondition.NEAR_MINT, null, null, 5000, 0, now)));
        jdbc.update("UPDATE cards SET detail_status = 'INDEXED' WHERE id = ?", indexed.id());

        String key = "pokemon:151";
        assertThat(catalog.packs(GameCode.POKEMON, null, enSet.id(), null)).singleElement().satisfies(pack -> {
            assertThat(pack.key()).isEqualTo(key);
            assertThat(pack.nameKo()).isEqualTo("포켓몬 카드 151");
            assertThat(pack.setIds()).containsExactlyInAnyOrder(enSet.id(), jaSet.id());
            assertThat(pack.editions()).containsExactly(
                    new CatalogView.PackEdition(CardLanguage.KO, List.of(), 0, 0),
                    new CatalogView.PackEdition(CardLanguage.JA, List.of(jaSet.id()), 2, 1),
                    new CatalogView.PackEdition(CardLanguage.EN, List.of(enSet.id()), 1, 1));
        });
        var inStock = catalog.cards(null, null, null, null, null, true, null, null, "price-asc", 0, 10, key, null);
        assertThat(inStock.items()).extracting(CatalogView.CardSummary::id).containsExactly(jaCard.id(), enCard.id());
        assertThat(inStock.items().getFirst().activeAsks()).containsExactly(new CatalogView.EditionAsk(CardLanguage.JA, 2500, japanese.id()));
        assertThat(inStock.items().getLast().activeAsks()).containsExactly(new CatalogView.EditionAsk(CardLanguage.EN, 5000, english.id()));

        var japanesePage = catalog.cards(null, null, null, null, null, false, null, null, "name", 0, 1, key, CardLanguage.JA);
        assertThat(japanesePage.totalElements()).isEqualTo(2);
        assertThat(japanesePage.totalPages()).isEqualTo(2);
        var korean = catalog.cards(null, null, null, null, null, false, null, null, "", 0, 10, key, CardLanguage.KO);
        assertThat(korean.items()).isEmpty();
        var manga = catalog.cards(null, null, null, null, VersionType.MANGA, false, null, null, "", 0, 10, key, CardLanguage.JA);
        assertThat(manga.items()).isEmpty();
    }

    @Autowired com.kant.cardhub.catalog.api.EditionReviewController editions;

    @Test
    @Transactional
    void officialLinkKeepsTradingIdentityAndRequiresExplicitReview() {
        UUID actor=user();
        UUID game=jdbc.queryForObject("select id from card_games where code='POKEMON'",UUID.class);
        var set=catalog.createSet(actor,game,"Verification","VERIFICATION",null);
        var card=catalog.createCard(actor,set.id(),"Review card","001",null,null,null,"R");
        var en=catalog.createVariant(actor,card.id(),"EN","Normal","R",null,VersionType.NORMAL,PrintType.HOLO,true);
        var ja=catalog.createVariant(actor,card.id(),"JA","Normal","R",null,VersionType.NORMAL,PrintType.HOLO,true);
        UUID trading=catalog.tradingEdition(en.id(),CardLanguage.JA);
        assertThat(editions.candidates(en.id(),CardLanguage.JA,"Review card").data())
            .anyMatch(row->row.getVariantId().equals(ja.id()) && row.getTradingId().equals(trading));
        prices.put(ja.id(),"CARDMARKET","EUR","TREND","proof",BigDecimal.TEN,Instant.now().minusSeconds(2),"*","JA");
        assertThat(prices.get(trading)).isEmpty();
        editions.verify(actor,trading,new com.kant.cardhub.catalog.api.EditionReviewController.Review(ja.id(),"발행사 도감 확인"));
        assertThat(catalog.tradingEdition(en.id(),CardLanguage.JA)).isEqualTo(trading);
        assertThat(catalog.variantEditions(ja.id())).anyMatch(v->ja.id().equals(v.officialVariantId()));
        assertThat(prices.get(trading)).hasSize(1);
        assertThat(market.priceGuide(trading).data().segments()).hasSize(1);
        assertThat(prices.get(en.id())).isEmpty();
        editions.verify(actor,trading,new com.kant.cardhub.catalog.api.EditionReviewController.Review(null,"연결 취소"));
        assertThat(prices.get(trading)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(GameCode.class)
    @Transactional
    void listsOnlyVerifiedEditionsAndTheirOwnPublicListings(GameCode gameCode) {
        UUID seller = user();
        UUID game = jdbc.queryForObject("SELECT id FROM card_games WHERE code = ?", UUID.class, gameCode.name());
        var enSet = catalog.createSet(seller, game, "English Set", "EDITION:EN", null);
        var jaSet = catalog.createSet(seller, game, "Japanese Set", "EDITION:JA", null);
        var koSet = catalog.createSet(seller, game, "Korean Set", "EDITION:KO", null);
        var enCard = catalog.createCard(seller, enSet.id(), "Comparable Card", "010", null, null, null, "R");
        var jaCard = catalog.createCard(seller, jaSet.id(), "Comparable Card", "018", null, null, null, "R");
        var koCard = catalog.createCard(seller, koSet.id(), "Comparable Card", "022", null, null, null, "R");
        VersionType type = gameCode == GameCode.ONE_PIECE ? VersionType.MANGA : VersionType.PARALLEL;
        var en = catalog.createVariant(seller, enCard.id(), "EN", "Art", "R", null, type, PrintType.HOLO, true);
        var ja = catalog.createVariant(seller, jaCard.id(), "JA", "Art", "R", null, type, PrintType.HOLO, true);
        var ko = catalog.createVariant(seller, koCard.id(), "KO", "Art", "R", null, type, PrintType.HOLO, true);
        var normal = catalog.createVariant(seller, jaCard.id(), "JA", "Regular", "R", null, VersionType.NORMAL, PrintType.HOLO, true);
        var otherArt = catalog.createVariant(seller, jaCard.id(), "JA", "Other Art", "R", null, type, PrintType.HOLO, true);
        var englishEdition = new CatalogView.PrintingEdition(CardLanguage.EN, enCard.id(), en.id());
        assertThat(catalog.variantEditions(en.id())).containsExactly(englishEdition);
        assertThatThrownBy(() -> catalog.setEnglishEdition(seller, normal.id(), en.id()))
                .isInstanceOf(com.kant.cardhub.common.error.BusinessException.class);
        catalog.setEnglishEdition(seller, ja.id(), en.id());
        catalog.setEnglishEdition(seller, ko.id(), en.id());

        var editions = catalog.variantEditions(en.id());
        assertThat(editions).containsExactlyInAnyOrder(englishEdition,
                new CatalogView.PrintingEdition(CardLanguage.JA, jaCard.id(), ja.id()),
                new CatalogView.PrintingEdition(CardLanguage.KO, koCard.id(), ko.id()));
        assertThat(catalog.variantEditions(ja.id())).isEqualTo(editions);

        Instant now = Instant.now();
        var prices = Map.of(en.id(), 1000L, ja.id(), 2000L, ko.id(), 3000L, normal.id(), 4000L, otherArt.id(), 5000L);
        for (var item : prices.entrySet()) {
            listings.save(Listing.create(seller, item.getKey(), CardCondition.NEAR_MINT, null, null, item.getValue(), 0, now));
        }
        listings.flush();
        for (var edition : editions) {
            var page = listingApi.search(edition.variantId(), null, null, "total", null, null, null, null, false, false, 0, 20).data();
            assertThat(page.items()).singleElement().satisfies(row -> {
                assertThat(row.cardVariantId()).isEqualTo(edition.variantId());
                assertThat(row.price()).isEqualTo(prices.get(edition.variantId()));
            });
        }
        catalog.setEnglishEdition(seller, ja.id(), null);
        assertThat(catalog.variantEditions(en.id())).noneMatch(edition -> edition.language() == CardLanguage.JA);
    }

    @Test
    @Transactional
    void aCardKeepsItsSelectedArtworkListingsAndDailyTrades() {
        UUID seller = user(), buyer = user();
        UUID game = jdbc.queryForObject("SELECT id FROM card_games WHERE code = 'ONE_PIECE'", UUID.class);
        var set = catalog.createSet(seller, game, "Pillars of Strength Test", "OP-DETAIL-TEST", null);
        var card = catalog.createCard(seller, set.id(), "Sogeking", "OP03-122", "저격왕", "Sogeking", null, "SEC");
        var normal = catalog.createVariant(seller, card.id(), "EN", "NORMAL", "SEC", "https://example.com/normal.jpg",
                VersionType.NORMAL, PrintType.NORMAL, true);
        var manga = catalog.createVariant(seller, card.id(), "EN", "MANGA", "SEC", "https://example.com/manga.jpg",
                VersionType.MANGA, PrintType.HOLO, true);
        entityManager.flush();
        jdbc.update("UPDATE cards SET image_url = ? WHERE id = ?", normal.imageUrl(), card.id());
        entityManager.clear();

        assertThat(catalog.cards(set.id(), GameCode.ONE_PIECE, "Sogeking", null, null, false, 0, 20).items())
                .singleElement().satisfies(row -> {
                    assertThat(row.editionVariantId()).isEqualTo(normal.id());
                    assertThat(row.imageUrl()).isEqualTo(normal.imageUrl());
                });
        assertThat(catalog.cards(set.id(), GameCode.ONE_PIECE, "Sogeking", null, VersionType.MANGA, false, 0, 20).items())
                .singleElement().satisfies(row -> {
                    assertThat(row.editionVariantId()).isEqualTo(manga.id());
                    assertThat(row.imageUrl()).isEqualTo(manga.imageUrl());
                });

        Instant now = Instant.now();
        var psa10 = new Grading("PSA", "10", null, "12345678");
        var graded = Listing.create(seller, manga.id(), null, psa10, null, 9000, 0, now.minusSeconds(60));
        var mint = Listing.create(seller, manga.id(), CardCondition.MINT, null, null, 7000, 0, now);
        var played = Listing.create(seller, manga.id(), CardCondition.LIGHT_PLAYED, null, null, 5000, 0, now);
        listings.saveAllAndFlush(List.of(graded, mint, played,
                Listing.create(seller, normal.id(), null, psa10, null, 1000, 0, now)));
        var filtered = listingApi.search(manga.id(), null, null, "total", null, "PSA_10", "PSA", "10", false, false, 0, 1).data();
        assertThat(filtered.totalElements()).isEqualTo(1);
        assertThat(filtered.items()).extracting(item -> item.id()).containsExactly(graded.getId());
        var sorted = listingApi.search(manga.id(), null, null, "condition", null, "RAW", null, null, false, false, 0, 1).data();
        assertThat(sorted.totalElements()).isEqualTo(2);
        assertThat(sorted.items()).extracting(item -> item.id()).containsExactly(mint.getId());

        ZoneId seoul = ZoneId.of("Asia/Seoul");
        LocalDate yesterday = LocalDate.now(seoul).minusDays(1);
        Instant soldAt = yesterday.atStartOfDay(seoul).plusMinutes(30).toInstant();
        recordTradeAt(seller, buyer, manga.id(), CardCondition.NEAR_MINT, null, 20000, soldAt);
        recordTradeAt(seller, buyer, manga.id(), CardCondition.NEAR_MINT, null, 40000, soldAt);
        recordTradeAt(seller, buyer, manga.id(), CardCondition.MINT, null, 80000, soldAt);
        recordTradeAt(seller, buyer, normal.id(), CardCondition.NEAR_MINT, null, 500, soldAt);
        var excluded = recordTradeAt(seller, buyer, manga.id(), CardCondition.NEAR_MINT, null, 90000, soldAt);
        excluded.exclude("REFUND", now);
        trades.saveAndFlush(excluded);
        var blocked = recordTradeAt(seller, buyer, manga.id(), CardCondition.NEAR_MINT, null, 100000, soldAt);
        var blockedListing = listings.findById(blocked.getListingId()).orElseThrow();
        blockedListing.block(seller, "Test fixture", now);
        listings.saveAndFlush(blockedListing);

        assertThat(market.history(manga.id(), "NEAR_MINT", null, null, null).data().points())
                .containsExactly(new MarketSegments.HistoryPoint(yesterday, 30000, 2));
        assertThat(market.history(normal.id(), "NEAR_MINT", null, null, null).data().points())
                .containsExactly(new MarketSegments.HistoryPoint(yesterday, 500, 1));
    }

    @Test
    @EnabledIfEnvironmentVariable(named="CARDHUB_LIVE_MARKETPLACE_TEST",matches="true")
    void realSourcesProvideOnlyIdentifiedReferenceQuotes() throws Exception {
        UUID run=store.startRun();
        for(String lang:List.of("EN","JA")) {
            String set=lang.equals("EN")?"swsh3":"SV2a",sourceId=lang.equals("EN")?"swsh3-136":"SV2a-201";
            store.applyDiscovery(run,lang,client.sets(lang));
            store.applySet(run,lang,set,client.set(lang,set));
            UUID id=jdbc.queryForObject("SELECT card_id FROM tcgdex_cards WHERE language=? AND source_id=?",UUID.class,lang,sourceId);
            preparation.prepare(id,false);
            store.applyCard(run,lang,sourceId,client.card(lang,sourceId));
            var variants=catalog.card(id).variants();
            assertThat(variants).isNotEmpty();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM reference_price_checks WHERE card_id=?",Integer.class,id)).isOne();
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM reference_prices p JOIN card_variants v ON v.id=p.variant_id
                    WHERE v.card_id=? AND p.price_language IS DISTINCT FROM v.language
                    """,Integer.class,id)).isZero();
            assertThat(variants).allMatch(v->v.effect()==null);
        }
    }

    @Test
    void onePiecePriceIsReusedFromTheSameSnapshot() {
        var node=mapper.createObjectNode();
        node.put("card_set_id","OPTEST-001").put("card_image_id","OPTEST-001").put("card_name","Test card").put("market_price",2.23).put("date_scraped",LocalDate.now(java.time.ZoneOffset.UTC).toString());
        var snapshot=new OnePieceSourceClient.Snapshot(List.of(new OnePieceSourceClient.SourceRow("set","OP-MARKET","Set",node)),1,0);
        var prepared=OnePieceSnapshot.prepare(snapshot,mapper);
        UUID run=onePiece.start();onePiece.apply(run,snapshot,prepared);
        UUID variant=jdbc.queryForObject("SELECT variant_id FROM catalog_source_variants WHERE source='OPTCG' AND source_key='set:OP-MARKET:OPTEST-001:OPTEST-001'",UUID.class);
        assertThat(market.priceGuide(variant).data().segments()).singleElement().satisfies(g->{
            assertThat(g.key()).isEqualTo(new PriceGuide.Key(null,null,null,null));
            assertThat(g.quotes()).singleElement().satisfies(q->assertThat(q.amount()).isEqualByComparingTo("2.23"));
        });
        assertThat(onePiece.hasCompletedRun()).isTrue();
        assertThat(segments.get(variant)).isEmpty();
        onePiece.fail(onePiece.start(),new RuntimeException("temporary"));
        assertThat(market.priceGuide(variant).data().rawStatus()).isEqualTo(PriceGuide.Status.FAILED);
        assertThat(market.priceGuide(variant).data().segments()).hasSize(1);
        catalog.variant(variant);
        onePiece.apply(onePiece.start(),snapshot,prepared);
        assertThat(prices.get(variant)).singleElement().satisfies(q->assertThat(q.amount()).isEqualByComparingTo("2.23"));
        node.put("date_scraped","10/14/2025").put("market_price","3.75");
        onePiece.apply(onePiece.start(),snapshot,OnePieceSnapshot.prepare(snapshot,mapper));
        assertThat(market.priceGuide(variant).data().segments().getFirst().quotes()).singleElement().satisfies(q->{
            assertThat(q.amount()).isEqualByComparingTo("3.75");
            assertThat(q.sourceUpdatedAt()).isEqualTo(Instant.parse("2025-10-14T00:00:00Z"));
            assertThat(q.stale()).isTrue();
        });
        node.put("date_scraped","02/30/2025");
        onePiece.apply(onePiece.start(),snapshot,OnePieceSnapshot.prepare(snapshot,mapper));
        assertThat(market.priceGuide(variant).data().segments()).isEmpty();
    }

    @Test
    void automaticFinishDoesNotMasqueradeAsNormalAndStampPrintingsAreDistinct() {
        UUID run=store.startRun();
        queue(run,"auto-print");
        var guessed=detail("auto-print");
        guessed.putArray("variants_detailed").addObject().put("variantId","generated").put("type","normal");
        store.applyCard(run,"EN","auto-print-001",guessed);
        UUID id=jdbc.queryForObject("select card_id from tcgdex_cards where source_id='auto-print-001'",UUID.class);
        var variant=catalog.card(id).variants().getFirst();
        assertThat(variant.listable()).isTrue();
        assertThat(variant.printType()).isEqualTo(PrintType.UNKNOWN);
        queue(run,"stamp-print");
        var card=detail("stamp-print");
        var rows=card.putArray("variants_detailed");
        rows.addObject().put("variantId","base-first").put("type","holo").put("stamp","first edition");
        rows.addObject().put("variantId","base-unlimited").put("type","holo");
        store.applyCard(run,"EN","stamp-print-001",card);
        UUID second=jdbc.queryForObject("select card_id from tcgdex_cards where source_id='stamp-print-001'",UUID.class);
        assertThat(catalog.card(second).variants()).hasSize(2)
            .anyMatch(v->v.gameAttributes().contains("first edition"));
    }

    @Test
    @Transactional
    void splitPrintingKeepsReferencedIdsAndOnlyReplacesUnusedVariants() {
        var run=store.startRun();
        for (String set:List.of("split-unused","split-listed")) {
            queue(run,set);
            String id=set+"-001";
            var source=detail(set);
            store.applyCard(run,"EN",id,source);
            var card=jdbc.queryForObject("select card_id from tcgdex_cards where source_id=?",UUID.class,id);
            var original=jdbc.queryForObject("select id from card_variants where card_id=?",UUID.class,card);
            UUID listing=null;
            if (set.equals("split-listed")) {
                listing=listings.saveAndFlush(Listing.create(user(),original,CardCondition.NEAR_MINT,null,null,
                        11000,0,Instant.now())).getId();
                assertThat(jdbc.queryForObject("select count(*) from available_listings where id=?",Long.class,listing)).isOne();
            }
            var rows=source.putArray("variants_detailed");
            rows.addObject().put("variantId","early").put("type","normal").put("stamp","first edition");
            rows.addObject().put("variantId","late").put("type","normal");
            store.applyCard(run,"EN",id,source);
            var variants=jdbc.queryForList("select id from card_variants where card_id=?",UUID.class,card);
            if (listing==null) {
                assertThat(variants).hasSize(2).doesNotContain(original);
            } else {
                assertThat(variants).containsExactly(original);
                assertThat(jdbc.queryForObject("select detail_status from cards where id=?",String.class,card))
                        .isEqualTo("REVIEW");
                assertThat(jdbc.queryForObject("select card_variant_id from listings where id=?",UUID.class,listing))
                        .isEqualTo(original);
                assertThat(jdbc.queryForObject("select count(*) from available_listings where id=?",Long.class,listing)).isZero();
            }
        }
    }

    @Test
    void indexDoesNotScheduleAllDetailsAndPrepareIsDeduplicated() {
        UUID run=store.startRun();
        queue(run,"market-index");
        UUID card=jdbc.queryForObject("SELECT card_id FROM tcgdex_cards WHERE language='EN' AND source_id='market-index-001'",UUID.class);
        assertThat(card).isNotNull();
        assertThat(jdbc.queryForObject("SELECT detail_status FROM cards WHERE id=?",String.class,card)).isEqualTo("INDEXED");
        assertThat(jdbc.queryForObject("SELECT requested FROM tcgdex_cards WHERE card_id=?",Boolean.class,card)).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM card_variants WHERE card_id=?",Integer.class,card)).isZero();
        assertThat(catalog.card(card).detailStatus()).isEqualTo("PENDING");
        preparation.prepare(card,false);
        assertThat(jdbc.queryForObject("SELECT requested FROM tcgdex_cards WHERE card_id=?",Boolean.class,card)).isTrue();
        assertThat(store.nextTask()).satisfies(task->{
            assertThat(task.kind()).isEqualTo(TcgdexCatalogStore.Kind.CARD);
            assertThat(task.id()).isEqualTo("market-index-001");
        });
        var retryAt=java.sql.Timestamp.from(Instant.now().plusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        jdbc.update("UPDATE tcgdex_cards SET next_fetch_at=? WHERE card_id=?",retryAt,card);
        preparation.prepare(card,true);
        assertThat(jdbc.queryForObject("SELECT next_fetch_at FROM tcgdex_cards WHERE card_id=?",java.sql.Timestamp.class,card)).isEqualTo(retryAt);
        ObjectNode detail=detail("market-index");
        assertThat(store.applyCard(run,"EN","market-index-001",detail).imported()).isEqualTo(1);
        var result=catalog.card(card);
        assertThat(result.detailStatus()).isEqualTo("READY");
        assertThat(result.thumbnailUrl()).endsWith("/low.webp");
        assertThat(result.variants().getFirst().gameAttributes()).doesNotContain("attacks","hp");
        assertThat(catalog.prepare(card).detailStatus()).isEqualTo("READY");
        assertThat(jdbc.queryForObject("SELECT requested FROM tcgdex_cards WHERE card_id=?",Boolean.class,card)).isFalse();
    }

    @Test
    void separateConditionsGradesAndLabelsAndPreserveOrderSnapshots() {
        UUID seller=user(),buyer=user();
        var psa9=new Grading("PSA","9",null,"12345678");
        var psa10=new Grading("PSA","10",null,"12345679");
        var bgs95=new Grading("BGS","9.5",null,null);
        var bgs10=new Grading("BGS","10",null,null);
        var black=new Grading("BGS","10","Black Label",null);
        recordTrade(seller,buyer,CardCondition.NEAR_MINT,null,1000);
        recordTrade(seller,buyer,CardCondition.NEAR_MINT,null,3000);
        recordTrade(seller,buyer,CardCondition.HEAVILY_PLAYED,null,500);
        recordTrade(seller,buyer,null,psa9,10000);
        recordTrade(seller,buyer,null,psa10,30000);
        recordTrade(seller,buyer,null,bgs95,20000);
        recordTrade(seller,buyer,null,bgs10,40000);
        recordTrade(seller,buyer,null,black,80000);
        var all=segments.get(VARIANT);
        assertThat(all).hasSize(7);
        assertThat(all.stream().filter(s->"NEAR_MINT".equals(s.condition())).findFirst().orElseThrow().median30d()).isEqualTo(2000);
        assertThat(all.stream().filter(s->"PSA".equals(s.gradingCompany())&&"10".equals(s.grade())).findFirst().orElseThrow().median30d()).isEqualTo(30000);
        assertThat(all.stream().filter(s->"Black Label".equals(s.label())).findFirst().orElseThrow().median30d()).isEqualTo(80000);
        assertThat(market.market(VARIANT,null,null,null,null).data().recentPrice()).isNull();
        assertThat(market.market(VARIANT,null,"BGS","9.5",null).data().median30d()).isEqualTo(20000);
        var listing=listings.saveAndFlush(Listing.create(seller,VARIANT,null,psa10,"Graded",35000,3000,Instant.now()));
        Order order=orderService.createSingle(buyer,listing.getId(),null,"Seoul test shipping address");
        var snapshot=order.getItems().getFirst();
        assertThat(snapshot.getGrading().getGrade()).isEqualTo("10");
        assertThat(snapshot.getCardConditionSnapshot()).isNull();
        jdbc.update("UPDATE listings SET grading_grade='9' WHERE id=?",listing.getId());
        var confirmed=new TradeCreationPort.ConfirmedOrder(order.getId(),buyer,seller,List.of(
            new TradeCreationPort.ConfirmedItem(snapshot.getId(),listing.getId(),VARIANT,snapshot.getUnitPrice(),snapshot.getCardConditionSnapshot(),snapshot.getGrading())));
        UUID trade=tradeService.createTrades(confirmed,Instant.now()).getFirst();
        assertThat(trades.findById(trade).orElseThrow().getGrading().getGrade()).isEqualTo("10");
        tradeService.exclude(trade,"REFUND",Instant.now());
        assertThat(segments.get(VARIANT).stream().filter(s->"PSA".equals(s.gradingCompany())&&"10".equals(s.grade())).findFirst().orElseThrow().volume30d()).isEqualTo(1);
        var counted=segments.get(VARIANT).stream().filter(s->"PSA".equals(s.gradingCompany())
                && "10".equals(s.grade())).findFirst().orElseThrow();
        assertThat(counted.excludedCount30d()).isOne();
        assertThat(counted.volume7d()).isOne();
        assertThat(counted.volume90d()).isOne();
        var ranking = publicMarket.rankings(GameCode.POKEMON, 0, 1);
        assertThat(ranking.hasNext()).isTrue();
        assertThat(ranking.items()).singleElement().satisfies(row -> {
            assertThat(row.card().variantId()).isEqualTo(VARIANT);
            assertThat(row.segment().condition()).isEqualTo("NEAR_MINT");
            assertThat(row.volume30d()).isEqualTo(2);
            assertThat(row.median30d()).isEqualTo(2000);
        });
        assertThat(publicMarket.trades(GameCode.POKEMON, 0, 100).items()).noneMatch(row -> row.id().equals(trade));
        assertThat(publicMarket.rankings(GameCode.ONE_PIECE, 0, 20).items()).isEmpty();
    }

    @Test
    void referencePriceNeedsMatchingProductAndUsesIndependentFx() throws Exception {
        var printing=mapper.createObjectNode();printing.putObject("thirdParty").put("tcgplayer",123).put("cardmarket",456);
        var pricing=printing.putObject("pricing");var tcg=pricing.putObject("tcgplayer");
        tcg.put("unit","USD").put("updated",Instant.now().toString());tcg.putObject("normal").put("productId",999).put("marketPrice",99);
        tcg.putObject("reverse-holofoil").put("productId",123).put("marketPrice",2);
        var cm=pricing.putObject("cardmarket");cm.put("unit","EUR").put("idProduct",456).put("trend",1).put("trend-holo",3).put("updated",Instant.now().toString());
        ExternalPriceMapping.pokemon(prices,VARIANT,"EN",printing,"REVERSE_HOLO",false,true);
        assertThat(market.priceGuide(VARIANT).data().segments()).isEmpty();
        cm.put("language","ja");
        ExternalPriceMapping.pokemon(prices,VARIANT,"EN",printing,"REVERSE_HOLO",false,true);
        assertThat(market.priceGuide(VARIANT).data().segments()).isEmpty();
        cm.put("language","en");
        ExternalPriceMapping.pokemon(prices,VARIANT,"EN",printing,"REVERSE_HOLO",false,false);
        assertThat(market.priceGuide(VARIANT).data().segments()).isEmpty();
        ExternalPriceMapping.pokemon(prices,VARIANT,"EN",printing,"REVERSE_HOLO",false,true);
        assertThat(market.priceGuide(VARIANT).data().segments()).singleElement().satisfies(g->
                assertThat(g.quotes()).singleElement().satisfies(q->{
                    assertThat(q.provider()).isEqualTo("CARDMARKET");
                    assertThat(q.krwReference()).isNull();
                }));
        assertThat(prices.get(VARIANT)).extracting(ReferencePriceStore.Quote::amount).containsExactly(new BigDecimal("3.000000"));
        assertThat(market.referencePrices(VARIANT,"PSA","10",null).data()).isEmpty();
        var fx=new EcbRateWorker(jdbc,Clock.systemUTC(),"http://unused");
        fx.save("<Envelope><Cube><Cube time='2026-11-10'><Cube currency='USD' rate='2'/><Cube currency='KRW' rate='3000'/></Cube></Cube></Envelope>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(prices.get(VARIANT)).singleElement().satisfies(q -> {
            assertThat(q.provider()).isEqualTo("CARDMARKET");
            assertThat(q.krwReference()).isEqualByComparingTo("9000");
        });
        assertThatThrownBy(()->fx.save("<!DOCTYPE a [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><a>&x;</a>".getBytes())).isInstanceOf(Exception.class);
    }

    @Test
    @Transactional
    void nullNumbersAndKoreanAliasesDoNotCrossGames() {
        UUID owner = user();
        UUID game = jdbc.queryForObject("select id from card_games where code='ONE_PIECE'", UUID.class);
        var set = catalog.createSet(owner, game, "Alias test", "ALIAS-TEST", null);
        entityManager.flush();
        jdbc.update("INSERT INTO cards(id,card_set_id,name,created_at,updated_at) VALUES(?,?,?,now(),now())",
                UUID.randomUUID(), set.id(), "DON!! Card");
        catalog.createCard(owner,set.id(),"Monkey.D.Luffy","OPTEST-001",null,"Monkey.D.Luffy",null,"SR");
        entityManager.flush();
        assertThat(catalog.packs(GameCode.ONE_PIECE,null,set.id(),null)).singleElement()
                .satisfies(pack->assertThat(pack.nameKo()).isEqualTo("Alias test"));
        assertThat(catalog.cards(set.id(),null,"루피",null,null,false,0,10).items().getFirst().setNameKo()).isNull();
        assertThat(catalog.cards(set.id(),null,"noMatch9402",null,null,false,0,10).totalElements()).isZero();
        assertThat(catalog.cards(set.id(),null,"루피",null,null,false,0,10).items())
                .extracting(CatalogView.CardSummary::name).containsExactly("Monkey.D.Luffy");
        assertThat(catalog.cards(set.id(),null,"DON!!",null,null,false,0,10).totalElements()).isEqualTo(1);
        assertThat(catalog.cards(null,GameCode.POKEMON,"리자몽",null,null,false,0,10).items())
                .extracting(CatalogView.CardSummary::name).contains("Charizard");
        assertThat(catalog.cards(set.id(),null,"optest 001",null,null,false,3,1).totalElements()).isEqualTo(1);
    }

    @Test
    @Transactional
    void aPriceFilteredRowUsesOnlyItsDisplayedPrinting() {
        UUID seller=user();
        UUID game=jdbc.queryForObject("SELECT id FROM card_games WHERE code='ONE_PIECE'",UUID.class);
        var set=catalog.createSet(seller,game,"Print test","PRINTS-A",null);
        var card=catalog.createCard(seller,set.id(),"Two pictures","P-1",null,null,null,"R");
        var normal=catalog.createVariant(seller,card.id(),"EN","A","R","https://example.com/a.png",
                VersionType.NORMAL,PrintType.NORMAL,true);
        var parallel=catalog.createVariant(seller,card.id(),"EN","B","R","https://example.com/b.png",
                VersionType.PARALLEL,PrintType.NORMAL,true);
        jdbc.update("update cards set image_url=? where id=?",normal.imageUrl(),card.id());
        listings.saveAndFlush(Listing.create(seller,parallel.id(),CardCondition.NEAR_MINT,null,null,30000,0,Instant.now()));
        var all=catalog.cards(set.id(),null,null,null,null,false,0,10);
        assertThat(all.items().getFirst().editionVariantId()).isEqualTo(normal.id());
        assertThat(all.items().getFirst().activeLowestAsk()).isNull();
        for (String sort:List.of("price-asc","price-desc","name")) {
            var row=catalog.cards(set.id(),null,null,null,null,sort.equals("name"),null,null,sort,0,1).items().getFirst();
            assertThat(row.editionVariantId()).isEqualTo(parallel.id());
            assertThat(row.activeLowestAsk()).isEqualTo(30000);
            assertThat(row.imageUrl()).isEqualTo(parallel.imageUrl());
        }
    }

    @Test
    @Transactional
    void minimumConditionAndReferenceSortUseTheirOwnPriceSources() {
        UUID seller=user();
        UUID game=jdbc.queryForObject("select id from card_games where code='ONE_PIECE'",UUID.class);
        var set=catalog.createSet(seller,game,"For sorting","ASK-TEST",null);
        var a=catalog.createCard(seller,set.id(),"First","01",null,null,null,"R");
        var b=catalog.createCard(seller,set.id(),"Second","02",null,null,null,"R");
        var first=catalog.createVariant(seller,a.id(),"EN","A","R","https://example.com/1.png",
                VersionType.NORMAL,PrintType.NORMAL,true);
        var second=catalog.createVariant(seller,b.id(),"EN","B","R","https://example.com/2.png",
                VersionType.NORMAL,PrintType.NORMAL,true);
        var now=Instant.now();
        listings.saveAllAndFlush(List.of(
                Listing.create(seller,first.id(),CardCondition.MINT,null,null,9000,0,now),
                Listing.create(seller,first.id(),CardCondition.LIGHT_PLAYED,null,null,500,0,now),
                Listing.create(seller,second.id(),CardCondition.NEAR_MINT,null,null,4000,0,now)));
        jdbc.update("""
            insert into verified_reference_prices(id,variant_id,segment,amount,currency,source_name,price_date,verified_at,verified_by)
            values (?,?,'*',6000,'KRW','Test',current_date,now(),?),
                   (?,?,'PSA:10:',50000,'KRW','Test',current_date,now(),?)
            """,UUID.randomUUID(),second.id(),seller,UUID.randomUUID(),first.id(),seller);
        var raw=prices.rawBatch(List.of(first.id(),second.id()));
        assertThat(raw.get(first.id())).isNull();
        assertThat(raw.get(second.id()).krwReference()).isEqualByComparingTo("6000");
        var refs=catalog.cards(set.id(),null,null,null,null,false,null,null,"reference-desc",0,10).items();
        assertThat(refs.getFirst().editionVariantId()).isEqualTo(second.id());
        assertThat(refs.getFirst().referencePrice()).isEqualTo(raw.get(second.id()));
        var asks=catalog.cards(set.id(),null,null,null,null,false,null,null,"price-desc",0,10,
                null,null,CardCondition.NEAR_MINT).items();
        assertThat(asks.getFirst().activeLowestAsk()).isEqualTo(9000L);
        var items=listingApi.search(first.id(),null,null,"priceAsc",CardCondition.NEAR_MINT,"RAW",null,null,
                false,false,0,10).data().items();
        assertThat(items).singleElement().satisfies(item->assertThat(item.price()).isEqualTo(9000L));
        jdbc.update("update cards set detail_status='REVIEW' where id=?",b.id());
        assertThat(prices.rawBatch(List.of(second.id())).get(second.id())).isNull();
        assertThat(market.priceGuide(second.id()).data().segments()).isEmpty();
    }

    private UUID user() {
        UUID id=UUID.randomUUID();
        jdbc.update("insert into users(id,nickname,role,status,birth_date,terms_agreed_at,created_at,updated_at) values(?,?,'USER','ACTIVE',date '1990-01-01',now(),now(),now())",
            id,"user-"+id.toString().substring(0,8));
        com.kant.cardhub.SellerFixture.verified(jdbc,id);
        return id;
    }
    private void recordTrade(UUID seller,UUID buyer,CardCondition condition,Grading grading,long price){
        recordTradeAt(seller, buyer, VARIANT, condition, grading, price, Instant.now());
    }
    private Trade recordTradeAt(UUID seller, UUID buyer, UUID variant, CardCondition condition,
                                Grading grading, long price, Instant occurredAt) {
        var listing = listings.saveAndFlush(Listing.create(seller, variant, condition, grading, "Test", price, 3000, occurredAt));
        String rawCondition = condition == null ? null : condition.name();
        var draft = new OrderItemDraft(listing.getId(), variant, "Card", price, 3000, null, rawCondition, null, grading);
        var order = orders.saveAndFlush(Order.create(buyer, seller, List.of(draft), "cipher", "test", occurredAt));
        order.beginPayment(buyer,order.getTotalAmount(),occurredAt);
        order.markPaid(occurredAt);
        order.markShipped(seller,occurredAt);
        order.markDelivered(occurredAt);
        order.confirm(buyer,occurredAt);
        orders.saveAndFlush(order);
        return trades.saveAndFlush(Trade.create(order.getId(), order.getItems().getFirst().getId(), listing.getId(),
                variant, buyer, seller, price, occurredAt, rawCondition, grading));
    }
    private void queue(UUID run,String setId){
        var list=mapper.createArrayNode();list.addObject().put("id",setId).put("name","Set");store.applyDiscovery(run,"EN",list);
        var set=mapper.createObjectNode();set.put("id",setId).put("name","Set");set.putObject("serie").put("id","physical");
        set.putArray("cards").addObject().put("id",setId+"-001").put("localId","001").put("name","Card").put("image","https://assets.tcgdex.net/en/test/card");store.applySet(run,"EN",setId,set);
    }
    private ObjectNode detail(String setId){
        var d=mapper.createObjectNode();d.put("id",setId+"-001").put("localId","001").put("name","Card").put("image","https://assets.tcgdex.net/en/test/card").put("hp",100);
        d.putObject("set").put("id",setId);d.putObject("variants").put("normal",true).put("firstEdition",false);
        d.putArray("attacks").addObject().put("name","Unneeded gameplay");return d;
    }
}
