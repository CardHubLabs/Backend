ALTER TABLE price_alerts ADD COLUMN target_price bigint;
ALTER TABLE price_alerts DROP CONSTRAINT price_alerts_threshold_percentage_check;
ALTER TABLE price_alerts ADD CONSTRAINT ck_alert_target CHECK (
    (target_price IS NULL AND threshold_percentage BETWEEN 1 AND 99)
    OR (target_price IS NOT NULL AND target_price BETWEEN 500 AND 100000000 AND threshold_percentage=0)
);
