ALTER TABLE card_variants
    ADD COLUMN english_variant_id UUID REFERENCES card_variants(id) ON DELETE SET NULL,
    ADD CONSTRAINT ck_card_variant_english_edition
        CHECK (english_variant_id IS NULL OR (language IN ('JA', 'KO') AND english_variant_id <> id));

CREATE UNIQUE INDEX uq_card_variant_english_edition_language
    ON card_variants (english_variant_id, language) WHERE english_variant_id IS NOT NULL;
