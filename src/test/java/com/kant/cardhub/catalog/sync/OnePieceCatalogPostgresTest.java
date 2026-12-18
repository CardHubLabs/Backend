package com.kant.cardhub.catalog.sync;

import com.kant.cardhub.catalog.application.CatalogService;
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

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "cardhub.catalog.one-piece.test-context=true")
@ActiveProfiles("postgres-test")
@Testcontainers(disabledWithoutDocker = true)
class OnePieceCatalogPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("cardhub").withUsername("cardhub").withPassword("cardhub")
            .waitingFor(new WaitAllStrategy().withStrategy(Wait.forListeningPort())
                    .withStrategy(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2)));
    @Autowired OnePieceCatalogStore store;
    @Autowired CatalogService catalog;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired OnePieceSourceClient source;

    @Test
    @EnabledIfEnvironmentVariable(named = "CARDHUB_LIVE_OPTCG_TEST", matches = "true")
    void importsTheLiveSnapshotIntoAnIsolatedDatabase() throws Exception {
        var snapshot = source.fetch();
        var prepared = OnePieceSnapshot.prepare(snapshot, mapper);
        UUID run = store.start();
        int imported = store.apply(run, snapshot, prepared);
        assertThat(imported).isPositive();
        int reviews = jdbc.queryForObject("SELECT review_count FROM catalog_sync_runs WHERE id = ?", Integer.class, run);
        System.out.println("LIVE_OPTCG fetched=" + snapshot.rows().size() + " imported=" + imported + " reviews=" + reviews);
        System.out.println("LIVE_OPTCG review reasons=" + jdbc.queryForList(
                "SELECT reason, count(*) AS count FROM catalog_sync_reviews WHERE run_id = ? GROUP BY reason", run));
    }

    @Test
    void repeatedSnapshotsKeepVariantIdentityAndAdministrativeChanges() {
        var first = snapshot("OP-TEST-1", "Test-001", "Test-001", "Character", "First effect");
        var parallel = snapshot("OP-TEST-1", "Test-001", "Test-001_p1", "Character (Parallel)", "First effect");
        var reprint = snapshot("OP-TEST-2", "Test-001", "Test-001_p2", "Character (Manga)", "First effect");
        var donData = mapper.createObjectNode();
        donData.put("card_name", "DON!! Card");
        donData.put("card_image_id", "don_test_1");
        var don = new OnePieceSourceClient.SourceRow("don", "DON", "DON!! Cards", donData);
        var snapshot = new OnePieceSourceClient.Snapshot(List.of(first, parallel, reprint, don), 2, 0);
        var prepared = OnePieceSnapshot.prepare(snapshot, mapper);
        UUID run = store.start();
        assertThat(store.apply(run, snapshot, prepared)).isEqualTo(4);
        List<UUID> ids = jdbc.queryForList("SELECT variant_id FROM catalog_source_variants WHERE source_key LIKE 'set:OP-TEST-%' ORDER BY source_key", UUID.class);
        assertThat(ids).hasSize(3);
        UUID variant = jdbc.queryForObject("SELECT variant_id FROM catalog_source_variants WHERE source_key = ?", UUID.class, "set:OP-TEST-1:Test-001:Test-001");
        UUID card = catalog.variant(variant).cardId();
        jdbc.update("UPDATE card_variants SET is_listable = false WHERE id = ?", variant);
        jdbc.update("UPDATE cards SET name_ko = '관리자 입력' WHERE id = ?", card);

        UUID secondRun = store.start();
        UUID donVariant = jdbc.queryForObject("SELECT variant_id FROM catalog_source_variants WHERE source_key = 'don:DON::don_test_1'", UUID.class);
        assertThat(catalog.card(catalog.variant(donVariant).cardId()).cardNumber()).isNull();
        assertThat(store.apply(secondRun, snapshot, prepared)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT variant_id FROM catalog_source_variants WHERE source_key = 'don:DON::don_test_1'", UUID.class)).isEqualTo(donVariant);
        assertThat(jdbc.queryForList("SELECT variant_id FROM catalog_source_variants WHERE source_key LIKE 'set:OP-TEST-%' ORDER BY source_key", UUID.class)).isEqualTo(ids);
        assertThat(catalog.variant(variant).listable()).isFalse();
        assertThat(catalog.variant(variant).effect()).isNull();
        assertThat(catalog.variant(variant).gameAttributes()).doesNotContain("card_power");
        assertThat(catalog.card(card).nameKo()).isEqualTo("관리자 입력");
        assertThat(catalog.card(card).variants()).hasSize(2);
    }

    @Test
    void databaseErrorRollsBackWholeSnapshot() {
        var row = snapshot("OP-ROLLBACK", "ROLL-001", "ROLL-001", "Character", "Effect");
        var snapshot = new OnePieceSourceClient.Snapshot(List.of(row), 1, 0);
        var normal = OnePieceSnapshot.prepare(snapshot, mapper).printings().getFirst();
        var invalid = new OnePieceSnapshot.Printing(normal.key() + "x", normal.setCode(), normal.setName(), "ROLL-002",
                "x".repeat(201), normal.imageId(), normal.image(), normal.rarity(), normal.effect(), normal.attributes(), normal.versionType(), normal.printType(), normal.payload());
        var prepared = new OnePieceSnapshot.Prepared(List.of(normal, invalid), List.of());
        UUID run = store.start();
        assertThatThrownBy(() -> store.apply(run, snapshot, prepared)).isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM card_sets WHERE code = 'OP-ROLLBACK'", Integer.class)).isZero();
    }

    private OnePieceSourceClient.SourceRow snapshot(String set, String number, String imageId, String name, String effect) {
        var node = mapper.createObjectNode();
        node.put("card_set_id", number);
        node.put("card_image_id", imageId);
        node.put("card_name", name);
        node.put("card_image", "https://example.org/" + imageId + ".png");
        node.put("rarity", "L");
        node.put("card_text", effect);
        node.put("card_power", "5000");
        return new OnePieceSourceClient.SourceRow("set", set, "Test set", node);
    }
}
