CREATE INDEX idx_provider_time ON provider_transactions(occurred_at);
CREATE VIEW provider_differences AS
WITH ledger AS (
    SELECT o.order_no, (p.approved_at AT TIME ZONE 'Asia/Seoul')::date AS day, 'DONE' AS event,
        p.amount AS amount, 1 AS expected, 0 AS actual
    FROM payments p JOIN orders o ON o.id=p.order_id WHERE p.status='APPROVED'
    UNION ALL
    SELECT o.order_no, (r.updated_at AT TIME ZONE 'Asia/Seoul')::date, 'CANCELED', -r.amount, 1, 0
    FROM refunds r JOIN orders o ON o.id=r.order_id WHERE r.status='APPROVED'
    UNION ALL
    SELECT order_no, (occurred_at AT TIME ZONE 'Asia/Seoul')::date, status, amount, 0, 1 FROM provider_transactions
), comparison AS (
    SELECT day, order_no, event, sum(expected) AS expected_count, sum(actual) AS actual_count,
        sum(amount * expected) AS expected_amount, sum(amount * actual) AS actual_amount
    FROM ledger GROUP BY day,order_no,event
)
SELECT c.*, o.id AS order_id FROM comparison c JOIN reconciliation_days d USING(day)
LEFT JOIN orders o ON o.order_no=c.order_no
WHERE expected_count<>actual_count OR expected_amount<>actual_amount;
