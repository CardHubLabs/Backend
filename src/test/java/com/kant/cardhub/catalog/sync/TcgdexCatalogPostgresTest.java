package com.kant.cardhub.catalog.sync;

import com.kant.cardhub.catalog.application.CatalogService;
import com.kant.cardhub.catalog.domain.PrintType;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "cardhub.catalog.tcgdex.test-context=true")
@ActiveProfiles("postgres-test")
@Testcontainers(disabledWithoutDocker = true)
class TcgdexCatalogPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("cardhub").withUsername("cardhub").withPassword("cardhub")
            .waitingFor(new WaitAllStrategy().withStrategy(Wait.forListeningPort())
                    .withStrategy(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2)));
    @Autowired TcgdexCatalogStore store;
    @Autowired JdbcTemplate jdbc;
    @Autowired CatalogService catalog;
    @Autowired ObjectMapper mapper;
    @Autowired TcgdexClient client;
    @Autowired DataSource dataSource;

    @Test
    @EnabledIfEnvironmentVariable(named = "CARDHUB_LIVE_TCGDEX_TEST", matches = "true")
    void importsRealEnglishAndJapaneseSamples() throws Exception {
        UUID run = store.startRun();
        store.applyDiscovery(run, "EN", client.sets("EN"));
        store.applyDiscovery(run, "JA", client.sets("JA"));
        store.applySet(run, "EN", "swsh3", client.set("EN", "swsh3"));
        store.applySet(run, "JA", "PMCG1", client.set("JA", "PMCG1"));
        store.applySet(run, "EN", "A1", client.set("EN", "A1"));
        assertThat(store.applyCard(run, "EN", "swsh3-136", client.card("EN", "swsh3-136")).imported()).isEqualTo(1);
        assertThat(store.applyCard(run, "JA", "PMCG1-001", client.card("JA", "PMCG1-001")).imported()).isEqualTo(1);
        assertThat(catalog.card(cardId("EN", "swsh3-136")).nameEn()).isNotBlank();
        assertThat(catalog.card(cardId("JA", "PMCG1-001")).nameJa()).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT is_digital FROM tcgdex_sets WHERE language='EN' AND source_id='A1'", Boolean.class)).isTrue();
    }

    @Test
    void languagesWithSameSetIdStaySeparateAndRepeatedSyncPreservesAdministration() {
        UUID run = store.startRun();
        queueSet(run, "EN", "shared-test", "English set", "physical", "shared-test-001", "001");
        queueSet(run, "JA", "shared-test", "日本語セット", "physical", "shared-test-001", "001");
        var en = detail("shared-test", "shared-test-001", "001", "English", true, true, true, true);
        var ja = detail("shared-test", "shared-test-001", "001", "日本語", true, false, false, false);
        assertThat(store.applyCard(run, "EN", "shared-test-001", en).imported()).isEqualTo(1);
        assertThat(store.applyCard(run, "JA", "shared-test-001", ja).imported()).isEqualTo(1);
        UUID enId = cardId("EN", "shared-test-001"), jaId = cardId("JA", "shared-test-001");
        assertThat(enId).isNotEqualTo(jaId);
        assertThat(catalog.card(enId).cardNumber()).isEqualTo("001");
        assertThat(catalog.card(enId).nameJa()).isNull();
        assertThat(catalog.card(jaId).nameEn()).isNull();
        var variants = catalog.card(enId).variants();
        assertThat(variants).extracting(v -> v.printType()).containsExactlyInAnyOrder(PrintType.NORMAL, PrintType.HOLO, PrintType.REVERSE_HOLO);
        assertThat(variants).allMatch(v -> !v.listable());
        assertThat(variants.getFirst().imageUrl()).isNull();
        assertThat(variants.getFirst().gameAttributes()).contains("firstEdition").doesNotContain("pricing");
        assertThat(variants.getFirst().effect()).isNull();
        assertThat(variants.getFirst().gameAttributes()).doesNotContain("attacks", "abilities", "hp");
        List<UUID> ids = variants.stream().map(v -> v.id()).sorted().toList();
        jdbc.update("UPDATE cards SET name_ko='관리자 입력', name='관리자 이름' WHERE id=?", enId);
        jdbc.update("UPDATE card_variants SET is_listable=true WHERE id=?", ids.getFirst());
        en.put("image", "https://assets.example/card");
        en.put("name", "Changed English");
        assertThat(store.applyCard(run, "EN", "shared-test-001", en).imported()).isEqualTo(1);
        assertThat(catalog.card(enId).variants().stream().map(v -> v.id()).sorted().toList()).isEqualTo(ids);
        assertThat(catalog.card(enId).nameKo()).isEqualTo("관리자 입력");
        assertThat(catalog.card(enId).name()).isEqualTo("관리자 이름");
        assertThat(catalog.card(enId).nameEn()).isEqualTo("Changed English");
        assertThat(catalog.variant(ids.getFirst()).listable()).isTrue();
        assertThat(catalog.variant(ids.getFirst()).imageUrl()).isEqualTo("https://assets.example/card/high.webp");
    }

    @Test
    void rejectsPocketAndQuarantinesPotentialSeedCollision() {
        UUID run = store.startRun();
        queueSet(run, "EN", "pocket-test", "Pocket", "tcgp", "pocket-test-1", "1");
        assertThat(jdbc.queryForObject("SELECT is_digital FROM tcgdex_sets WHERE language='EN' AND source_id='pocket-test'", Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tcgdex_cards WHERE set_source_id='pocket-test'", Integer.class)).isZero();
        queueSet(run, "EN", "base1", "Base Set", "base", "base1-4", "4");
        var charizard = detail("base1", "base1-4", "4", "Charizard", false, true, false, true);
        assertThat(store.applyCard(run, "EN", "base1-4", charizard).reviews()).isEqualTo(1);
        assertThat(cardId("EN", "base1-4")).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog_sync_reviews WHERE run_id=?", Integer.class, run)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cards WHERE id='30000000-0000-0000-0000-000000000001'", Integer.class)).isEqualTo(1);
    }

    @Test
    void failedTasksAreRetriedAndCheckpointedWithoutLosingCards() {
        UUID run = store.startRun();
        queueSet(run, "JA", "resume-test", "Resume", "physical", "resume-test-TG01", "TG01");
        var task = new TcgdexCatalogStore.Task(TcgdexCatalogStore.Kind.CARD, "JA", "resume-test-TG01", 0);
        store.failTask(task, new IllegalStateException("temporary failure"));
        assertThat(jdbc.queryForObject("SELECT failures FROM tcgdex_cards WHERE language='JA' AND source_id='resume-test-TG01'", Integer.class)).isEqualTo(1);
        assertThatThrownBy(() -> store.applySet(run, "JA", "resume-test", mapper.createObjectNode().put("id", "resume-test")))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tcgdex_cards WHERE source_id='resume-test-TG01'", Integer.class)).isEqualTo(1);
        var data = detail("resume-test", "resume-test-TG01", "TG01", "カード", true, false, false, false);
        store.applyCard(run, "JA", "resume-test-TG01", data);
        UUID id = cardId("JA", "resume-test-TG01");
        assertThat(catalog.card(id).cardNumber()).isEqualTo("TG01");
        assertThat(jdbc.queryForObject("SELECT failures FROM tcgdex_cards WHERE language='JA' AND source_id='resume-test-TG01'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT next_fetch_at > now() + interval '23 hours' AND next_fetch_at < now() + interval '31 days' FROM tcgdex_cards WHERE language='JA' AND source_id='resume-test-TG01'", Boolean.class)).isTrue();
        store.applyCard(run, "JA", "resume-test-TG01", data);
        assertThat(jdbc.queryForObject("SELECT next_fetch_at > now() + interval '23 hours' FROM tcgdex_cards WHERE language='JA' AND source_id='resume-test-TG01'", Boolean.class)).isTrue();
    }

    @Test
    void changedBriefIsRefetchedAndMissingCardsAreKept() {
        UUID run = store.startRun();
        queueSet(run, "EN", "refresh-test", "Refresh", "physical", "refresh-test-01", "01");
        var data = detail("refresh-test", "refresh-test-01", "01", "Before", true, false, false, false);
        store.applyCard(run, "EN", "refresh-test-01", data);
        UUID original = cardId("EN", "refresh-test-01");
        var set = mapper.createObjectNode();
        set.put("id", "refresh-test"); set.put("name", "Refresh"); set.putObject("serie").put("id", "physical");
        var cards = set.putArray("cards");
        cards.addObject().put("id", "refresh-test-01").put("localId", "01").put("name", "Changed brief");
        cards.addObject().put("id", "refresh-test-02").put("localId", "02").put("name", "New card");
        store.applySet(run, "EN", "refresh-test", set);
        assertThat(jdbc.queryForObject("SELECT next_fetch_at < now() + interval '1 minute' FROM tcgdex_cards WHERE language='EN' AND source_id='refresh-test-01'", Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tcgdex_cards WHERE language='EN' AND source_id='refresh-test-02'", Integer.class)).isEqualTo(1);
        var later = mapper.createObjectNode();
        later.put("id", "refresh-test"); later.put("name", "Refresh"); later.putObject("serie").put("id", "physical");
        later.putArray("cards").addObject().put("id", "refresh-test-02").put("localId", "02").put("name", "New card");
        store.applySet(run, "EN", "refresh-test", later);
        assertThat(cardId("EN", "refresh-test-01")).isEqualTo(original);
    }

    @Test
    void missingEditionInformationDoesNotMakePrintingListable() {
        UUID run = store.startRun();
        queueSet(run, "EN", "edition-test", "Edition", "physical", "edition-test-01", "01");
        var data = detail("edition-test", "edition-test-01", "01", "Unknown edition", true, false, false, false);
        ((ObjectNode) data.path("variants")).remove("firstEdition");
        store.applyCard(run, "EN", "edition-test-01", data);
        assertThat(catalog.card(cardId("EN", "edition-test-01")).variants()).allMatch(v -> !v.listable());
    }

    @Test
    void taskSelectionPrioritizesDiscoveryAndRateLimitStopsAllLanguages() {
        jdbc.update("UPDATE tcgdex_discovery SET next_scan_at = now() + interval '1 day'");
        jdbc.update("UPDATE tcgdex_sets SET next_scan_at = now() + interval '1 day'");
        jdbc.update("UPDATE tcgdex_cards SET next_fetch_at = now() + interval '1 day'");
        jdbc.update("UPDATE tcgdex_discovery SET next_scan_at = now() - interval '1 second' WHERE language='JA'");
        TcgdexCatalogStore.Task task = store.nextTask();
        assertThat(task.kind()).isEqualTo(TcgdexCatalogStore.Kind.DISCOVERY);
        assertThat(task.language()).isEqualTo("JA");
        try {
            store.failTask(task, new TcgdexClient.RateLimitedException(120));
            assertThat(store.nextTask()).isNull();
            assertThat(jdbc.queryForObject("SELECT next_request_at > now() + interval '100 seconds' FROM tcgdex_control WHERE id=1", Boolean.class)).isTrue();
        } finally {
            jdbc.update("UPDATE tcgdex_control SET next_request_at = now() - interval '5 minutes' WHERE id=1");
        }
    }

    @Test
    void workerIndexesCatalogueThenHydratesOnlyRequestedCards() throws Exception {
        jdbc.update("UPDATE tcgdex_discovery SET next_scan_at = now() - interval '5 minutes'");
        jdbc.update("UPDATE tcgdex_sets SET next_scan_at = now() + interval '1 day'");
        jdbc.update("UPDATE tcgdex_cards SET next_fetch_at = now() + interval '1 day'");
        jdbc.update("UPDATE tcgdex_control SET next_request_at = now() - interval '5 minutes'");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body;
            if (path.endsWith("/sets")) body = "[{\"id\":\"e2e-set\",\"name\":\"Test set\"}]";
            else if (path.endsWith("/sets/e2e-set")) body = "{\"id\":\"e2e-set\",\"name\":\"Test set\",\"serie\":{\"id\":\"physical\"},\"cards\":[{\"id\":\"e2e-set-001\",\"localId\":\"001\",\"name\":\"Test\"}]}";
            else body = "{\"id\":\"e2e-set-001\",\"localId\":\"001\",\"name\":\"Test\",\"set\":{\"id\":\"e2e-set\"},\"variants\":{\"normal\":true}}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        var testClient = new TcgdexClient(mapper, "http://127.0.0.1:" + server.getAddress().getPort(), 0);
        var worker = new TcgdexCatalogWorker(dataSource, testClient, store, 20);
        try {
            worker.poll();
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
            int imported = 0;
            while (System.nanoTime() < deadline && imported < 2) {
                Thread.sleep(50);
                imported = jdbc.queryForObject("SELECT count(*) FROM tcgdex_cards WHERE source_id='e2e-set-001' AND card_id IS NOT NULL", Integer.class);
            }
            assertThat(imported).isEqualTo(2);
            assertThat(cardId("EN", "e2e-set-001")).isNotEqualTo(cardId("JA", "e2e-set-001"));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM cards WHERE id IN (SELECT card_id FROM tcgdex_cards WHERE source_id='e2e-set-001') AND detail_status='INDEXED'",Integer.class)).isEqualTo(2);
            catalog.prepare(cardId("EN","e2e-set-001"));
            deadline=System.nanoTime()+java.time.Duration.ofSeconds(15).toNanos();
            int ready=0;
            while(System.nanoTime()<deadline && ready<1){
                worker.poll();Thread.sleep(50);
                ready=jdbc.queryForObject("SELECT count(*) FROM cards WHERE id IN (SELECT card_id FROM tcgdex_cards WHERE source_id='e2e-set-001') AND detail_status='READY'",Integer.class);
            }
            assertThat(ready).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT detail_status FROM cards WHERE id=?",String.class,cardId("JA","e2e-set-001"))).isEqualTo("INDEXED");
        } finally {
            worker.shutdown();
            server.stop(0);
        }
    }

    private UUID cardId(String language, String id) {
        return jdbc.queryForObject("SELECT card_id FROM tcgdex_cards WHERE language = ? AND source_id = ?", UUID.class, language, id);
    }

    private void queueSet(UUID run, String language, String id, String name, String serie, String cardId, String local) {
        var list = mapper.createArrayNode();
        list.addObject().put("id", id).put("name", name);
        store.applyDiscovery(run, language, list);
        var set = mapper.createObjectNode();
        set.put("id", id); set.put("name", name); set.put("releaseDate", "2024-01-01");
        set.putObject("serie").put("id", serie);
        set.putArray("cards").addObject().put("id", cardId).put("localId", local).put("name", "Brief name");
        store.applySet(run, language, id, set);
    }

    private ObjectNode detail(String set, String id, String local, String name, boolean normal, boolean holo, boolean reverse, boolean first) {
        var card = mapper.createObjectNode();
        card.put("id", id); card.put("localId", local); card.put("name", name); card.put("rarity", "Rare");
        card.putObject("set").put("id", set);
        var variants = card.putObject("variants");
        variants.put("normal", normal); variants.put("holo", holo); variants.put("reverse", reverse); variants.put("firstEdition", first);
        card.putArray("abilities").addObject().put("name", "Ability").put("effect", "Ability text");
        card.putArray("attacks").addObject().put("name", "Attack").put("effect", "Attack text");
        card.putObject("pricing").put("market", 123);
        return card;
    }
}
