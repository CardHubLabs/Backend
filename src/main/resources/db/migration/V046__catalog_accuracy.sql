-- Keep the original source text and identifiers for review and repeat imports.
ALTER TABLE card_variants ADD COLUMN op_colors text, ADD COLUMN op_cost integer, ADD COLUMN op_type text;
CREATE FUNCTION project_op_attributes() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE attrs jsonb;
BEGIN
    IF NEW.game_attributes IS NOT NULL AND pg_input_is_valid(NEW.game_attributes,'jsonb') THEN
        attrs := NEW.game_attributes::jsonb;
    END IF;
    NEW.op_colors := nullif(trim(both ',' from regexp_replace(upper(attrs->>'card_color'),'[^A-Z]+',',','g')),'');
    NEW.op_type := nullif(upper(trim(attrs->>'card_type')),'');
    NEW.op_cost := CASE WHEN attrs->>'card_cost' ~ '^[0-9]{1,3}$' THEN (attrs->>'card_cost')::integer END;
    RETURN NEW;
END $$;
CREATE TRIGGER op_projection BEFORE INSERT OR UPDATE OF game_attributes ON card_variants
 FOR EACH ROW EXECUTE FUNCTION project_op_attributes();
UPDATE card_variants SET game_attributes=game_attributes WHERE game_attributes LIKE '%"card_color"%';

CREATE FUNCTION catalog_match(words text, printing text, query text, translated text)
RETURNS boolean LANGUAGE plpgsql IMMUTABLE PARALLEL SAFE AS $$
DECLARE hay text := lower(words || ' ' || coalesce(printing,''));
BEGIN
    IF strpos(hay,lower(query))>0 OR strpos(hay,lower(translated))>0 THEN RETURN true; END IF;
    IF query ~ '[[:space:]]' OR translated ~ '[[:space:]]' THEN
        IF cardhub_matches(query,hay) OR cardhub_matches(translated,hay) THEN RETURN true; END IF;
    END IF;
    IF length(query)<3 THEN RETURN false; END IF;
    hay := catalog_key(hay);
    RETURN strpos(hay,nullif(catalog_key(query),''))>0 OR strpos(hay,nullif(catalog_key(translated),''))>0;
END $$;

-- Labels are alternate spellings of the same grade. Keep raw historical input.
CREATE FUNCTION normalized_slab(company text,label text) RETURNS text LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE words text;
BEGIN
    IF label IS NULL THEN RETURN NULL; END IF;
    words := upper(regexp_replace(trim(label),'[[:space:]/+-]+',' ','g'));
    words := replace(replace(replace(replace(replace(words,'블랙 라벨','BLACK LABEL'),'블랙라벨','BLACK LABEL'),'프리스틴','PRISTINE'),'젬민트','GEM MINT'),'민트','MINT');
    words := trim(regexp_replace(words,'\m(PSA|BGS|BECKETT|CGC|SGC|10|[1-9]([.]5)?|GEM|GM|MT|MINT|NM|NEAR|EX|EXCELLENT|VG|VERY|GOOD|GD|FAIR|FR|POOR|PR|AUTH|AUTHENTIC|ALTERED)\M','','g'));
    IF words='' THEN RETURN NULL; END IF;
    IF words ~ '^BLACK( +(LABEL|PRISTINE))*$' THEN RETURN 'Black Label'; END IF;
    IF words='PRISTINE' THEN RETURN CASE WHEN company IN ('CGC','SGC') THEN 'Pristine' END; END IF;
    RETURN trim(label);
END $$;
CREATE TABLE grade_label_history (source_table text, row_id uuid, original_label text NOT NULL, PRIMARY KEY(source_table,row_id));
DO $$
DECLARE tbl text;
BEGIN
    FOREACH tbl IN ARRAY ARRAY['listings','trades','order_items'] LOOP
        EXECUTE format('INSERT INTO grade_label_history SELECT %L,id,grading_label FROM %I WHERE grading_label IS DISTINCT FROM normalized_slab(grading_company,grading_label)',tbl,tbl);
        EXECUTE format('UPDATE %I SET grading_label=normalized_slab(grading_company,grading_label) WHERE grading_label IS DISTINCT FROM normalized_slab(grading_company,grading_label)',tbl);
    END LOOP;
END $$;
CREATE INDEX catalog_review_key ON catalog_sync_reviews(source_key,md5(payload));
CREATE INDEX IF NOT EXISTS idx_editions_anchor_id ON card_variants(english_variant_id) WHERE english_variant_id IS NOT NULL;
