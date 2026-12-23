-- Search terms are literals. Never treat a missing number as a wildcard.
CREATE OR REPLACE FUNCTION cardhub_matches(needle text, haystack text) RETURNS boolean
LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT NOT EXISTS (
        SELECT 1 FROM regexp_split_to_table(lower(trim(coalesce(needle,''))), '[[:space:]]+') AS word
        WHERE strpos(lower(coalesce(haystack,'')),word)=0
    )
$$;

CREATE FUNCTION catalog_key(text) RETURNS text LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT regexp_replace(lower(coalesce($1,'')), '[[:space:]·・.,:/''’_()!-]+', '', 'g')
$$;

ALTER TABLE tcgdex_control ADD COLUMN backfill_after timestamptz NOT NULL DEFAULT now();
ALTER TABLE card_variants ADD COLUMN source_name text;
UPDATE card_variants v SET source_name=m.source_name
FROM catalog_source_variants m WHERE m.variant_id=v.id;
CREATE INDEX idx_card_variant_edition ON card_variants(card_id,language,version_type);
CREATE INDEX idx_visible_listing_price ON listings(card_variant_id,price)
 WHERE status='ACTIVE' AND moderation_status='CLEAR';

-- Detailed cards fetched before stamp/foil were retained must be reviewed against their source.
UPDATE tcgdex_cards SET requested=true,next_fetch_at=least(next_fetch_at,now())
WHERE details_fetched_at IS NOT NULL AND last_error IS NULL;
