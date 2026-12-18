CREATE FUNCTION cardhub_matches(needle text, haystack text) RETURNS boolean
LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT NOT EXISTS (
        SELECT 1 FROM regexp_split_to_table(lower(trim(needle)), '[[:space:]]+') AS word
        WHERE strpos(lower(haystack),word)=0
    )
$$;
CREATE INDEX idx_public_seller ON listings(seller_id,price,id)
    WHERE status='ACTIVE' AND moderation_status='CLEAR';
CREATE INDEX idx_psa_cards ON listings(card_variant_id,(price+shipping_fee))
    WHERE status='ACTIVE' AND moderation_status='CLEAR' AND grading_company='PSA';
