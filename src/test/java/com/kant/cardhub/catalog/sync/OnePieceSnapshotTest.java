package com.kant.cardhub.catalog.sync;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OnePieceSnapshotTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void preservesPrintingsAcrossSetsAndQuarantinesAmbiguousOrUnidentifiedRows() {
        var base = row("set", "OP-01", "OP01-001", "OP01-001", "Zoro");
        var parallel = row("set", "OP-01", "OP01-001", "OP01-001_p1", "Zoro (Parallel)");
        var manga = row("set", "OP-05", "OP01-001", "OP01-001_p2", "Zoro (Manga)");
        var promo = row("promo", "PROMO", "P-001", "P-001_pr1", "Promo");
        var don = row("don", "DON", "", "don_1", "DON!!");
        var collisionA = row("set", "OP-01", "OP01-002", "OP01-002", "First");
        var collisionB = row("set", "OP-01", "OP01-002", "OP01-002", "Second");
        var missing = row("don", "DON", "", "", "DON!!");
        var snapshot = new OnePieceSourceClient.Snapshot(List.of(base, base, parallel, manga, promo, don, collisionA, collisionB, missing), 2, 1);

        var result = OnePieceSnapshot.prepare(snapshot, mapper);
        assertThat(result.printings()).hasSize(5);
        assertThat(result.printings()).extracting(OnePieceSnapshot.Printing::versionType)
                .containsExactlyInAnyOrder("NORMAL", "PARALLEL", "MANGA", "PROMO", "UNKNOWN");
        assertThat(result.printings()).extracting(OnePieceSnapshot.Printing::printType).containsOnly("UNKNOWN");
        assertThat(result.reviews()).hasSize(3);
        assertThat(result.printings()).noneMatch(p -> "OP01-002".equals(p.number()));
        assertThat(result.printings()).anyMatch(p -> p.imageId().equals("don_1") && p.number() == null);
    }

    private OnePieceSourceClient.SourceRow row(String category, String set, String number, String imageId, String name) {
        var node = mapper.createObjectNode();
        node.put("card_set_id", number);
        node.put("card_image_id", imageId);
        node.put("card_name", name);
        node.put("card_image", "https://example.org/" + imageId + ".png");
        node.put("card_text", "Effect");
        node.put("card_power", "5000");
        return new OnePieceSourceClient.SourceRow(category, set, "Test set", node);
    }
}
