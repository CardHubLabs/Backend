-- Generate the calendar once even when many orders are waiting for the same day.
CREATE VIEW missing_provider_days AS
WITH period AS (
    SELECT min((approved_at AT TIME ZONE 'Asia/Seoul')::date) AS first_day,
           (now() AT TIME ZONE 'Asia/Seoul')::date-1 AS yesterday
    FROM payments WHERE status='APPROVED'
)
SELECT first_day+i AS day FROM period
CROSS JOIN LATERAL generate_series(0,yesterday-first_day) AS gap(i)
WHERE NOT EXISTS (SELECT FROM reconciliation_days d WHERE d.day=first_day+i);

CREATE VIEW pending_provider_checks AS
SELECT p.order_id FROM payments p WHERE p.status='APPROVED' AND (
    p.approved_at IS NULL OR
    (p.approved_at AT TIME ZONE 'Asia/Seoul')::date >= (now() AT TIME ZONE 'Asia/Seoul')::date OR
    (p.approved_at AT TIME ZONE 'Asia/Seoul')::date <= (SELECT max(day) FROM missing_provider_days)
);
