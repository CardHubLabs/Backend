\set ON_ERROR_STOP on
BEGIN TRANSACTION READ ONLY;
SELECT current_database() AS db, max(version::int) AS migration,
       count(*) FILTER (WHERE NOT success) AS failed FROM flyway_schema_history WHERE version ~ '^[0-9]+$';
SELECT name, last_ran_at, failed,
       last_ran_at IS NULL OR last_ran_at < now() - interval '1 second' * 3 * expected_seconds AS stale
FROM worker_health ORDER BY name;
SELECT count(*) AS unexpected_real_payout_records FROM transfer_receipts;
SELECT count(*) AS pending_item_refunds FROM item_refunds WHERE state IN ('PROCESSING','UNKNOWN');
SELECT day, event, count(*) AS differences FROM provider_differences GROUP BY day, event ORDER BY day, event;
SELECT count(*) AS verified_accounts FROM seller_profiles WHERE verified_at IS NOT NULL;
SELECT count(*) AS active_listings FROM listings WHERE status = 'ACTIVE';
ROLLBACK;
