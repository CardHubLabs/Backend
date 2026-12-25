-- Same language only. No fallback between raw, named conditions, or graded segments.
CREATE VIEW raw_reference_quotes AS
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
    JOIN card_variants source_v ON source_v.id=q.variant_id
    JOIN cards source_c ON source_c.id=source_v.card_id AND source_c.detail_status<>'REVIEW'
    JOIN card_variants v ON v.id=q.target_id JOIN cards c ON c.id=v.card_id AND c.detail_status<>'REVIEW'
)
SELECT DISTINCT ON (target_id) * FROM priced
ORDER BY target_id,stale,(krw IS NULL),(provider='VERIFIED') DESC,source_updated_at DESC,provider,price_kind,product_id;

CREATE FUNCTION raw_condition_rank(condition_name text) RETURNS int LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT CASE condition_name WHEN 'MINT' THEN 0 WHEN 'NEAR_MINT' THEN 1 WHEN 'LIGHT_PLAYED' THEN 2
        WHEN 'MODERATELY_PLAYED' THEN 3 WHEN 'HEAVILY_PLAYED' THEN 4 ELSE 5 END
$$;
