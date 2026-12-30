-- Source for 2027 Korean holidays: https://www.kasa.go.kr/prog/plcyBrf/brief/kor/sub01_01_04/view.do?plcyBrfNo=431
-- Weekends are already excluded by return_progress(). Review temporary closures separately.
INSERT INTO non_working_days(day) VALUES
 ('2027-01-01'),('2027-02-08'),('2027-02-09'),('2027-03-01'),('2027-05-03'),('2027-05-05'),
 ('2027-05-13'),('2027-07-19'),('2027-08-16'),('2027-09-14'),('2027-09-15'),('2027-09-16'),
 ('2027-10-04'),('2027-10-11'),('2027-12-27')
ON CONFLICT DO NOTHING;

ALTER TABLE item_refunds ADD COLUMN next_lookup_at timestamptz, ADD COLUMN lookup_count int NOT NULL DEFAULT 0;
CREATE INDEX refund_retry ON item_refunds(next_lookup_at,started_at) WHERE state IN ('UNKNOWN','PROCESSING');

-- Retain the totals comparison and also catch two offsetting errors, or a wrong receipt with the same amount.
ALTER VIEW provider_differences RENAME TO provider_total_differences;
CREATE VIEW provider_differences AS
SELECT * FROM provider_total_differences
UNION ALL
SELECT d.day,o.order_no,'CANCEL_RECEIPT',1::bigint, count(t.transaction_key),-x.amount::numeric,
       coalesce(sum(t.amount),0),o.id
FROM item_refunds x JOIN orders o ON o.id=x.order_id
JOIN reconciliation_days d ON d.day=(x.completed_at AT TIME ZONE 'Asia/Seoul')::date
LEFT JOIN provider_transactions t ON t.transaction_key=x.transaction_key AND t.order_no=o.order_no
   AND t.status='CANCELED' AND (t.occurred_at AT TIME ZONE 'Asia/Seoul')::date=d.day
WHERE x.state='APPROVED'
GROUP BY d.day,o.order_no,o.id,x.ticket_id
HAVING count(t.transaction_key)<>1 OR sum(t.amount)<>-x.amount;

-- The action endpoint re-reads this projection under the order and settlement locks.
CREATE VIEW payout_readiness AS
SELECT s.id,s.order_id,s.created_at,s.status,s.claimed_by,
       a.id=s.account_id AND (u.status='ACTIVE' OR p.verification_id=s.release_verification_id) AS account_matches,
       NOT EXISTS(SELECT 1 FROM payments pay WHERE pay.order_id=o.id AND pay.status='APPROVED')
          OR EXISTS(SELECT 1 FROM pending_provider_checks c WHERE c.order_id=o.id)
          OR EXISTS(SELECT 1 FROM item_refunds x WHERE x.order_id=o.id AND x.state='APPROVED'
              AND NOT EXISTS(SELECT 1 FROM reconciliation_days d
                WHERE d.day=(x.completed_at AT TIME ZONE 'Asia/Seoul')::date AND d.checked_at>=x.completed_at))
          AS sync_required
FROM settlements s JOIN orders o ON o.id=s.order_id
JOIN users u ON u.id=s.seller_id
JOIN seller_profiles p ON p.user_id=u.id AND p.verified_at IS NOT NULL
JOIN payout_accounts a ON a.seller_id=u.id AND a.verified_at IS NOT NULL AND a.retired_at IS NULL
LEFT JOIN order_risk_reviews r ON r.order_id=o.id
LEFT JOIN business_orders b ON b.order_id=o.id
WHERE o.status='CONFIRMED' AND NOT o.dispute_open
  AND (r.order_id IS NULL OR r.resolved_at IS NOT NULL)
  AND (u.status='ACTIVE' OR (u.status='SUSPENDED' AND r.reviewed_by IS NOT NULL))
  AND (b.order_id IS NULL OR (b.withdraw_until<=now() AND p.seller_type='SOLE_TRADER'))
  AND NOT EXISTS(SELECT 1 FROM support_tickets t WHERE t.order_id=o.id AND t.dispute AND t.status='OPEN')
  AND NOT EXISTS(SELECT 1 FROM order_items i JOIN listings l ON i.listing_id=l.id
                    WHERE i.order_id=o.id AND l.moderation_status='BLOCKED')
  AND NOT EXISTS(SELECT 1 FROM provider_differences d WHERE d.order_id=o.id);
