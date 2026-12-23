-- A verified link preserves the identifiers already used by listings, orders and trades.
ALTER TABLE card_variants ADD COLUMN official_variant_id uuid UNIQUE REFERENCES card_variants,
    ADD CONSTRAINT ck_official_target CHECK (official_variant_id IS NULL OR
        (seller_declared AND official_variant_id<>id));

-- Fail closed if an imported finish or a language ever changes.
CREATE VIEW verified_edition_sources AS
    SELECT d.id AS trading_id,v.id AS official_id
    FROM card_variants d JOIN card_variants v ON v.id=d.official_variant_id
    WHERE d.seller_declared AND NOT v.seller_declared AND v.english_variant_id IS NULL
      AND d.language=v.language AND d.version_type=v.version_type AND d.print_type=v.print_type;

-- Automatically generated type guesses are insufficient evidence for a finish.
UPDATE card_variants SET print_type='UNKNOWN'
WHERE version LIKE 'TCGDEX:%' AND game_attributes LIKE '%"variantId":"generated"%';
UPDATE card_variants d SET print_type='UNKNOWN' FROM card_variants en
WHERE en.id=d.english_variant_id AND d.seller_declared AND en.version LIKE 'TCGDEX:%'
    AND en.game_attributes LIKE '%"variantId":"generated"%';
