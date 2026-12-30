-- Run with psql -X -v ON_ERROR_STOP=1 -f ops/reconcile.sql using a read-only role.
-- Only internal IDs and reason codes are returned. An empty result is not proof of a bank transfer.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '60s';
WITH item_totals AS (
    SELECT order_id,sum(goods) goods,sum(shipping) shipping,sum(amount) refunded,sum(recovery_due) recovered
    FROM item_refunds WHERE state='APPROVED' GROUP BY order_id
), issues(kind, target_id) AS (
    SELECT 'ORDER_ITEM_TOTAL', o.id FROM orders o
    LEFT JOIN LATERAL (
        SELECT sum(i.unit_price) AS subtotal, max(i.shipping_fee_snapshot) AS shipping
        FROM order_items i WHERE i.order_id = o.id
    ) lines ON true
    WHERE o.item_subtotal IS DISTINCT FROM lines.subtotal OR o.shipping_fee IS DISTINCT FROM lines.shipping
    UNION ALL
    SELECT 'PAYMENT_MISMATCH', o.id FROM orders o LEFT JOIN payments p ON p.order_id = o.id
    WHERE o.status IN ('PAID','SHIPPED','DELIVERED','CONFIRMED','REFUND_REQUESTED','REFUNDED')
      AND (p.status IS DISTINCT FROM 'APPROVED' OR p.amount <> o.total_amount OR p.buyer_id <> o.buyer_id)
    UNION ALL
    SELECT 'PAYMENT_UNRESOLVED', id FROM payments
    WHERE status IN ('UNKNOWN','CONFIRMING') AND (manual_review_required OR created_at < now() - interval '10 minutes')
    UNION ALL
    SELECT 'REFUND_UNRESOLVED', id FROM refunds
    WHERE (status IN ('UNKNOWN','PROCESSING') OR (status='REQUESTED' AND EXISTS (
        SELECT 1 FROM orders o WHERE o.id=refunds.order_id AND refund_actor IN ('SELLER','ADMIN'))))
        AND (manual_review_required OR requested_at < now() - interval '10 minutes')
    UNION ALL
    SELECT 'SHIPPING_FEE_LIMIT',id FROM listings WHERE shipping_fee > 50000
    UNION ALL
    SELECT 'REFUND_MISMATCH', o.id FROM orders o LEFT JOIN refunds r ON r.order_id = o.id
    LEFT JOIN item_totals x ON x.order_id=o.id
    WHERE (o.status = 'REFUNDED') <> (coalesce(r.status = 'APPROVED',false) OR coalesce(x.refunded,0)=o.total_amount)
       OR x.refunded>o.total_amount OR (x.refunded>0 AND r.status='APPROVED')
       OR r.amount <> o.total_amount OR r.buyer_id <> o.buyer_id
    UNION ALL
    SELECT 'MISSING_SETTLEMENT', o.id FROM orders o LEFT JOIN settlements s ON s.order_id = o.id
    WHERE o.status = 'CONFIRMED' AND s.id IS NULL
    UNION ALL
    SELECT 'SETTLEMENT_MISMATCH', s.id FROM settlements s JOIN orders o ON s.order_id = o.id
    LEFT JOIN item_totals x ON x.order_id=o.id
    WHERE s.seller_id <> o.seller_id OR s.fee <> round(s.goods::numeric * o.fee_bps / 10000)
       OR s.amount <> s.goods+s.shipping-s.fee
       OR s.amount-coalesce(x.recovered,0) <> o.total_amount-coalesce(x.refunded,0)
              -round((o.item_subtotal-coalesce(x.goods,0))*o.fee_bps/10000)
       OR (coalesce(x.recovered,0)=0 AND (s.goods<>o.item_subtotal-coalesce(x.goods,0)
           OR s.shipping<>o.shipping_fee-coalesce(x.shipping,0)))
       OR (s.status='SCHEDULED' AND (o.dispute_open OR o.status <> 'CONFIRMED'))
       OR (o.status = 'REFUNDED' AND s.status NOT IN ('REVERSED','RECOVERED','RECOVERY_REQUIRED')
           AND NOT (s.status='PAID' AND coalesce(x.recovered,0)=s.amount))
    UNION ALL
    SELECT 'ITEM_REFUND_MISMATCH', r.ticket_id FROM item_refunds r
    WHERE state='APPROVED' AND (transaction_key IS NULL OR goods IS DISTINCT FROM
        (SELECT sum(i.unit_price) FROM refund_lines l JOIN order_items i ON i.id=l.item_id
          WHERE l.ticket_id=r.ticket_id AND i.order_id=r.order_id AND i.returned_at IS NOT NULL))
    UNION ALL
    SELECT 'ITEM_REFUND_PENDING',ticket_id FROM item_refunds
    WHERE state='UNKNOWN' OR (state='PROCESSING' AND started_at<now()-interval '2 minutes')
       OR (state='REQUESTED' AND refund_due_at<=now())
    UNION ALL
    SELECT 'ITEM_RECOVERY_REQUIRED',ticket_id FROM item_refunds WHERE recovery_due>0 AND recovered_at IS NULL
    UNION ALL
    SELECT 'BATCH_MISMATCH',b.id FROM payout_batches b
    WHERE b.amount IS DISTINCT FROM (SELECT sum(amount) FROM payout_allocations a WHERE a.batch_id=b.id)
       OR (b.status='PAID' AND (NOT EXISTS(SELECT 1 FROM transfer_receipts t
            WHERE t.reference=b.reference AND t.transfer_id=b.id)
            OR EXISTS(SELECT 1 FROM payout_allocations a JOIN settlements s ON s.id=a.settlement_id
                WHERE a.batch_id=b.id AND (s.amount<>a.amount OR s.account_id<>b.account_id
                OR s.payout_ref IS DISTINCT FROM 'allocation:'||b.id||':'||s.id))))
    UNION ALL
    SELECT 'PAYOUT_RECEIPT_MISSING', s.id FROM settlements s
    WHERE s.status IN ('PAID','RECOVERY_REQUIRED','RECOVERED') AND NOT EXISTS (
        SELECT 1 FROM settlement_transactions t WHERE t.settlement_id=s.id
            AND t.action IN ('PAY','RECORD_TRANSFER') AND t.amount=s.amount AND t.reference=s.payout_ref)
    UNION ALL
    SELECT 'PAYOUT_CLAIM_PENDING', id FROM settlements WHERE claimed_at < now() - interval '1 hour'
    UNION ALL
    SELECT 'PROVIDER_DIFFERENCE', order_id FROM provider_differences
    UNION ALL
    SELECT 'PROVIDER_DAY_MISSING',p.order_id FROM pending_provider_checks p
        JOIN settlements s ON p.order_id=s.order_id JOIN payments pay ON pay.order_id=p.order_id
        WHERE s.status IN ('SCHEDULED','HELD') AND (pay.approved_at AT TIME ZONE 'Asia/Seoul')::date
            < (now() AT TIME ZONE 'Asia/Seoul')::date
            AND COALESCE(pay.provider_code,'') NOT LIKE 'STUB%'
    UNION ALL
    SELECT 'PAYOUT_RECOVERY_REQUIRED', id FROM settlements WHERE status='RECOVERY_REQUIRED'
    UNION ALL
    SELECT 'RETURN_OVERDUE',ticket_id FROM order_returns
    WHERE status='APPROVED' AND approved_at<=now()-interval '72 hours'
    UNION ALL
    SELECT 'RETURN_DISPUTED',ticket_id FROM order_returns WHERE status='DISPUTED'
    UNION ALL
    SELECT 'SHIPPED_TOO_LONG',order_id FROM delayed_shipments
    UNION ALL
    SELECT 'RISK_REVIEW',r.order_id FROM order_risk_reviews r JOIN orders o ON o.id=r.order_id
      WHERE r.resolved_at IS NULL AND o.status NOT IN ('CANCELLED','REFUNDED')
    UNION ALL
    SELECT 'SHIPPING_OVERDUE',id FROM orders WHERE status='PAID' AND ship_by<now()
    UNION ALL
    SELECT 'DISPUTE_MISMATCH', o.id FROM orders o
    WHERE o.dispute_open <> EXISTS (SELECT 1 FROM support_tickets t
        WHERE t.order_id=o.id AND t.dispute AND t.status='OPEN')
    UNION ALL
    SELECT 'UNVERIFIED_LISTING', l.id FROM listings l
    WHERE l.status IN ('ACTIVE','RESERVED') AND NOT EXISTS (
        SELECT 1 FROM seller_profiles p JOIN payout_accounts a ON a.seller_id=p.user_id
        JOIN users u ON u.id=p.user_id WHERE p.user_id=l.seller_id AND u.status='ACTIVE'
            AND p.verified_at IS NOT NULL AND a.verified_at IS NOT NULL AND a.retired_at IS NULL)
    UNION ALL
    SELECT 'INVALID_OFFER_SETTLEMENT', i.id FROM order_items i JOIN orders o ON o.id=i.order_id
    JOIN offers f ON f.id=i.source_offer_id
    WHERE o.status IN ('PAID','SHIPPED','DELIVERED','CONFIRMED','REFUND_REQUESTED','REFUNDED')
      AND (f.status <> 'CONSUMED' OR f.listing_id <> i.listing_id OR f.buyer_id <> o.buyer_id
           OR i.unit_price > coalesce(f.counter_price, f.offered_price)
           OR i.unit_price > i.list_price)
    UNION ALL
    SELECT 'REFUNDED_TRADE_INCLUDED', t.id FROM trades t JOIN orders o ON o.id=t.order_id
    WHERE o.status='REFUNDED' AND NOT t.excluded
)
SELECT kind, target_id FROM issues ORDER BY kind, target_id;
COMMIT;
