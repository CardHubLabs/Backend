-- Preserve the upstream key, including its image suffix, for future imports.
CREATE TABLE printing_reviews (
    variant_id uuid PRIMARY KEY REFERENCES card_variants, original_card uuid NOT NULL REFERENCES cards,
    original_image text, original_name text, problem text NOT NULL,
    state text NOT NULL DEFAULT 'OPEN' CHECK(state IN ('OPEN','RELEASED','RETIRED')),
    created_at timestamptz NOT NULL DEFAULT now(), reviewed_at timestamptz, reviewed_by uuid REFERENCES users
);
CREATE VIEW blocked_printings AS
    SELECT variant_id AS id FROM printing_reviews WHERE state<>'RELEASED' AND problem<>'UNLIMITED_ART'
    UNION SELECT d.id FROM card_variants d JOIN printing_reviews r
       ON r.variant_id IN (d.english_variant_id,d.official_variant_id) WHERE r.state<>'RELEASED' AND r.problem<>'UNLIMITED_ART';

CREATE TABLE corrected_numbers(card_id uuid PRIMARY KEY REFERENCES cards, original text NOT NULL);
INSERT INTO corrected_numbers
    SELECT c.id,c.card_number FROM cards c JOIN card_sets s ON s.id=c.card_set_id
    JOIN card_games g ON g.id=s.game_id WHERE g.code='ONE_PIECE'
      AND c.card_number IN ('P-029_r1','P-030_r1','P-041_r1','P-061_r1','P-057_p1','P-058_p1','P-059_p1','P-060_p1')
      AND NOT EXISTS(SELECT FROM cards c2 WHERE c2.card_set_id=c.card_set_id AND c2.card_number=split_part(c.card_number,'_',1));
UPDATE cards c SET card_number=split_part(n.original,'_',1) FROM corrected_numbers n WHERE c.id=n.card_id;

INSERT INTO printing_reviews(variant_id,original_card,original_image,original_name,problem)
    SELECT v.id,c.id,v.image_url,v.source_name,
      CASE WHEN c.card_number='OP05-067' THEN 'WRONG_CARD'
           WHEN c.card_number='OP09-093' THEN 'GOLD_SILVER' ELSE 'UNLIMITED_ART' END
    FROM card_variants v JOIN cards c ON c.id=v.card_id
    WHERE (c.card_number='OP05-067' AND v.source_image_id='OP09-051_p2')
       OR (c.card_number='OP09-093' AND v.source_image_id IN ('OP09-093_p4','OP09-093_p5'))
       OR (c.id='30000000-0000-0000-0000-000000000001' AND v.version='UNLIMITED' AND v.image_url IS NULL);

-- Only move an untraded, unlinked, unambiguously identifiable printing. Leave historical references intact.
WITH fixed AS (
    UPDATE card_variants v SET card_id=target.id,updated_at=now()
    FROM cards src JOIN cards target ON target.card_set_id=src.card_set_id
    JOIN card_sets s ON s.id=target.card_set_id
    WHERE v.card_id=src.id AND src.card_number='OP05-067' AND s.code='OP-09'
      AND target.card_number='OP09-051' AND target.name LIKE 'Buggy%' AND v.source_name LIKE 'Buggy%'
      AND v.source_image_id='OP09-051_p2' AND v.language='EN'
      AND NOT EXISTS(SELECT 1 FROM listings WHERE card_variant_id=v.id)
      AND NOT EXISTS(SELECT 1 FROM card_variants d WHERE v.id IN (d.english_variant_id,d.official_variant_id))
      AND NOT EXISTS(SELECT 1 FROM card_variants dup WHERE dup.card_id=target.id AND dup.source_image_id=v.source_image_id)
    RETURNING v.id
)
UPDATE printing_reviews SET state='RELEASED',reviewed_at=now() WHERE variant_id IN (SELECT id FROM fixed);

UPDATE card_variants SET is_listable=false WHERE id IN (SELECT id FROM blocked_printings);
-- Avoid a stale cover showing the artwork for a different printing.
UPDATE cards c SET (image_url,thumbnail_url)=(SELECT image_url,image_url FROM card_variants v WHERE v.card_id=c.id
    AND v.is_listable ORDER BY (version_type='NORMAL') DESC,v.id LIMIT 1)
    WHERE id IN (SELECT original_card FROM printing_reviews WHERE problem<>'UNLIMITED_ART');

INSERT INTO notifications(id,user_id,type,title,message,reference_type,reference_id,dedupe_key)
    SELECT gen_random_uuid(),seller_id,'LISTING_MODERATION','판본 확인이 필요합니다.',
      '카드명과 그림을 대조할 때까지 새 주문을 받지 않습니다. 진행 중인 주문은 주문 내역에서 확인해 주세요.',
      'LISTING',id,'printing-review:'||id FROM listings
      WHERE card_variant_id IN (SELECT id FROM blocked_printings) AND status IN ('ACTIVE','RESERVED')
    ON CONFLICT DO NOTHING;

CREATE FUNCTION protect_printing() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.is_listable AND EXISTS(SELECT FROM blocked_printings WHERE id=NEW.id) THEN
        NEW.is_listable:=false;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER printing_status BEFORE UPDATE OF is_listable ON card_variants
    FOR EACH ROW EXECUTE FUNCTION protect_printing();

CREATE OR REPLACE VIEW public_trades AS
    SELECT t.* FROM trades t JOIN orders o ON o.id=t.order_id JOIN listings l ON l.id=t.listing_id
    WHERE NOT t.excluded AND l.moderation_status='CLEAR' AND NOT o.dispute_open AND o.status='CONFIRMED'
    AND NOT EXISTS(SELECT 1 FROM blocked_printings b WHERE b.id=t.card_variant_id);

-- Same language only. No fallback between raw, named conditions, or graded segments.
CREATE OR REPLACE VIEW raw_reference_quotes AS
WITH quotes AS (
    SELECT p.variant_id,p.provider,p.price_kind,p.currency,p.amount,p.product_id,
           p.source_updated_at,p.fetched_at,null::text source_name
    FROM reference_prices p JOIN card_variants v ON v.id=p.variant_id AND p.price_language=v.language
    WHERE p.segment='*' AND p.provider IN ('OPTCG','CARDMARKET','TCGGRAPH')
      AND p.source_updated_at<=now()
    UNION ALL
    SELECT variant_id,'VERIFIED','VERIFIED',currency,amount,id::text,
           price_date::timestamp AT TIME ZONE 'Asia/Seoul',verified_at,source_name
    FROM verified_reference_prices WHERE segment='*' AND retired_at IS NULL
      AND price_date<=(now() AT TIME ZONE 'Asia/Seoul')::date
), linked AS (
    SELECT q.variant_id target_id,q.* FROM quotes q UNION ALL
    SELECT s.trading_id,q.* FROM quotes q JOIN verified_edition_sources s ON s.official_id=q.variant_id
), priced AS (
    SELECT q.*,fx.krw_rate,fx.rate_date,
        CASE WHEN q.currency='KRW' THEN q.amount ELSE round(q.amount*fx.krw_rate) END AS krw,
        CASE WHEN q.provider='VERIFIED' THEN q.source_updated_at<now()-interval '7 days'
          ELSE q.fetched_at<now()-interval '1 day' OR q.source_updated_at<now()-interval '2 days' END stale
    FROM linked q LEFT JOIN fx_rates fx ON fx.currency=q.currency
    JOIN card_variants source_v ON source_v.id=q.variant_id AND NOT EXISTS(SELECT 1 FROM blocked_printings b WHERE b.id=source_v.id)
    JOIN cards source_c ON source_c.id=source_v.card_id AND source_c.detail_status<>'REVIEW'
    JOIN card_variants v ON v.id=q.target_id AND NOT EXISTS(SELECT 1 FROM blocked_printings b WHERE b.id=v.id) JOIN cards c ON c.id=v.card_id AND c.detail_status<>'REVIEW'
)
SELECT DISTINCT ON (target_id) * FROM priced
ORDER BY target_id,stale,(krw IS NULL),(provider='VERIFIED') DESC,source_updated_at DESC,provider,price_kind,product_id;


CREATE FUNCTION deduplicate_catalog_review() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS(SELECT FROM catalog_sync_reviews r WHERE r.source_key IS NOT DISTINCT FROM NEW.source_key
      AND md5(r.payload)=md5(NEW.payload) AND r.reason=NEW.reason AND r.payload=NEW.payload) THEN RETURN NULL; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER distinct_catalog_review BEFORE INSERT ON catalog_sync_reviews
    FOR EACH ROW EXECUTE FUNCTION deduplicate_catalog_review();
