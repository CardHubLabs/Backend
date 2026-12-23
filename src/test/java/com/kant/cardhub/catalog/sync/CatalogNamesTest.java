package com.kant.cardhub.catalog.sync;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class CatalogNamesTest {
    @Test void matchingAndAliasesAreSeparate() {
        assertThat(CatalogNames.onePiece("OP01-001")).isEqualTo("롤로노아 조로");
        assertThat(CatalogNames.onePiece(null)).isNull();
        assertThat(CatalogNames.pokemon("JA","SV6","004","SV6-004","name")).isEqualTo("볼비트");
        assertThat(CatalogNames.pokemon("EN","SV6","004","SV6-004","name")).isNull();
        assertThat(CatalogNames.search("ONE_PIECE","루피")).isEqualTo("luffy");
        assertThat(CatalogNames.search("POKEMON","리자몽ex")).isEqualTo("charizard ex");
    }
}
