package com.kant.cardhub.catalog.sync;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class CatalogNamesTest {
    @org.junit.jupiter.api.Test
    void galleryArtAndNamesRequireVerifiedKeys() {
        assertThat(TcgdexCatalogStore.galleryImage("EN","swsh9tg","TG01",null))
                .isEqualTo("https://assets.tcgdex.net/en/swsh/swsh9/TG01");
        assertThat(TcgdexCatalogStore.galleryImage("JA","swsh9tg","TG01",null)).isNull();
        assertThat(TcgdexCatalogStore.galleryImage("EN","swsh9tg","01",null)).isNull();
        assertThat(CatalogNames.verifiedEnglishName("Pikachu","unknown")).isNull();
        assertThat(CatalogNames.rarity("JA","base1-4")).isNull();
    }
    @Test void matchingAndAliasesAreSeparate() {
        assertThat(CatalogNames.onePiece("OP01-001")).isEqualTo("롤로노아 조로");
        assertThat(CatalogNames.onePiece(null)).isNull();
        assertThat(CatalogNames.pokemon("JA","SV6","004","SV6-004","バルビート")).isEqualTo("볼비트");
        assertThat(CatalogNames.pokemon("JA","SV6","004","SV6-004","エネルギーシール")).isNull();
        assertThat(CatalogNames.pokemon("EN","SV6","004","SV6-004","name")).isNull();
        assertThat(CatalogNames.search("ONE_PIECE","루피")).isEqualTo("luffy");
        assertThat(CatalogNames.search("POKEMON","리자몽ex")).isEqualTo("charizard ex");
    }
}
