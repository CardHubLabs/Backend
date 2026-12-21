-- Keep the exact language proof separate from a product id (some feeds pool languages).
ALTER TABLE reference_prices ADD COLUMN price_language varchar(2);
UPDATE reference_prices p SET price_language = 'EN'
FROM card_variants v WHERE p.variant_id=v.id AND p.provider='OPTCG' AND v.language='EN';
UPDATE reference_prices p SET price_language = v.language
FROM card_variants v JOIN external_printings e ON e.variant_id=v.id
WHERE p.variant_id=v.id AND p.provider='TCGGRAPH' AND p.product_id=e.product_id;

ALTER TABLE catalog_sync_runs ADD COLUMN includes_prices boolean NOT NULL DEFAULT false;
ALTER TABLE tcgdex_cards ADD COLUMN price_priority boolean NOT NULL DEFAULT false;
ALTER TABLE tcgdex_control ADD COLUMN pilot_started boolean NOT NULL DEFAULT false;

-- Retain previous versions on correction and withdrawal. Only the active row is public.
CREATE TABLE verified_reference_prices (
    id uuid PRIMARY KEY,
    variant_id uuid NOT NULL REFERENCES card_variants,
    segment varchar(120) NOT NULL,
    amount numeric(16,2) NOT NULL CHECK (amount > 0),
    currency varchar(3) NOT NULL CHECK (currency IN ('KRW','USD','EUR')),
    source_name varchar(120) NOT NULL CHECK (trim(source_name)<>''),
    price_date date NOT NULL,
    verified_at timestamptz NOT NULL,
    verified_by uuid NOT NULL REFERENCES users,
    retired_at timestamptz,
    retired_by uuid REFERENCES users,
    CHECK ((retired_at IS NULL) = (retired_by IS NULL))
);
CREATE UNIQUE INDEX verified_reference_current ON verified_reference_prices(variant_id,segment)
    WHERE retired_at IS NULL;
