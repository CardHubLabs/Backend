CREATE TABLE trade_watch(
    order_id uuid PRIMARY KEY REFERENCES orders, reasons text NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
    reviewed_at timestamptz,reviewed_by uuid REFERENCES users, decision text
);
CREATE INDEX buyer_seller_paid ON orders(buyer_id,seller_id,paid_at) WHERE paid_at IS NOT NULL;
CREATE FUNCTION flag_paid_order() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE flags text;
BEGIN
    SELECT concat_ws(',',
      CASE WHEN 3 <= (SELECT count(*) FROM orders o WHERE o.buyer_id=NEW.buyer_id AND o.seller_id=NEW.seller_id
          AND o.paid_at BETWEEN NEW.paid_at-interval '7 days' AND NEW.paid_at
          AND o.status NOT IN ('CANCELLED','REFUNDED')) THEN 'REPEAT_PAIR' END,
      CASE WHEN EXISTS (
        SELECT 1 FROM order_items i WHERE i.order_id=NEW.id AND i.unit_price>=2*(
            SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY t.price) FROM public_trades t
            WHERE t.order_id<>NEW.id AND t.card_variant_id=i.card_variant_id
            AND t.occurred_at>=NEW.paid_at-interval '30 days' AND t.occurred_at<NEW.paid_at
            AND t.card_condition IS NOT DISTINCT FROM i.card_condition_snapshot
            AND t.grading_company IS NOT DISTINCT FROM i.grading_company
            AND t.grading_grade IS NOT DISTINCT FROM i.grading_grade
            AND t.grading_label IS NOT DISTINCT FROM i.grading_label
        )) THEN 'PRICE_2X' END) INTO flags;
    IF flags<>'' THEN INSERT INTO trade_watch(order_id,reasons) VALUES (NEW.id,flags) ON CONFLICT DO NOTHING; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER order_watch AFTER UPDATE OF status ON orders
 FOR EACH ROW WHEN (NEW.status='PAID' AND OLD.status='PAYMENT_PENDING') EXECUTE FUNCTION flag_paid_order();
ALTER TABLE settlements ADD COLUMN release_verification_id uuid;
