ALTER TABLE order_items ADD COLUMN returned_at timestamptz;
CREATE TABLE item_refunds (
 ticket_id uuid PRIMARY KEY REFERENCES order_returns(ticket_id),order_id uuid NOT NULL REFERENCES business_orders,
 actor_id uuid REFERENCES users,goods bigint NOT NULL CHECK(goods>0),shipping bigint NOT NULL CHECK(shipping>=0),
 amount bigint NOT NULL CHECK(amount=goods+shipping), remaining bigint NOT NULL CHECK(remaining>=0),
 return_payer text NOT NULL CHECK(return_payer IN ('BUYER','SELLER')),
 state text NOT NULL CHECK(state IN ('REQUESTED','PROCESSING','UNKNOWN','APPROVED','CLOSED')),
 transaction_key varchar(200) UNIQUE, requested_at timestamptz NOT NULL DEFAULT now(),started_at timestamptz,
 approved_at timestamptz,received_at timestamptz,refund_due_at timestamptz,completed_at timestamptz,
 recovery_due bigint NOT NULL DEFAULT 0, recovery_ref varchar(120) UNIQUE,recovered_at timestamptz
);
CREATE UNIQUE INDEX one_item_refund_open ON item_refunds(order_id) WHERE state IN ('REQUESTED','PROCESSING','UNKNOWN');
CREATE TABLE refund_lines (
 ticket_id uuid REFERENCES item_refunds, item_id uuid REFERENCES order_items, unit_price bigint NOT NULL,
 PRIMARY KEY(ticket_id,item_id)
);
CREATE TABLE non_working_days (day date PRIMARY KEY);
CREATE FUNCTION return_progress() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status=OLD.status THEN RETURN NEW; END IF;
    IF EXISTS(SELECT 1 FROM item_refunds WHERE ticket_id=NEW.ticket_id AND state IN ('PROCESSING','UNKNOWN','APPROVED')) THEN
        RAISE EXCEPTION 'Refund requires reconciliation' USING ERRCODE='23514';
    END IF;
    UPDATE item_refunds SET
      state=CASE WHEN NEW.status IN ('REJECTED','CANCELED') THEN 'CLOSED' ELSE state END,
      approved_at=NEW.approved_at,received_at=CASE WHEN NEW.status='RECEIVED' THEN now() ELSE received_at END,
      refund_due_at=CASE WHEN NEW.status='RECEIVED' THEN (
       SELECT (day+1)::timestamp AT TIME ZONE 'Asia/Seoul' FROM (
        SELECT (now() AT TIME ZONE 'Asia/Seoul')::date+i AS day FROM generate_series(1,60) i
       ) dates WHERE extract(isodow FROM day)<=5 AND NOT EXISTS(SELECT 1 FROM non_working_days h WHERE h.day=dates.day)
       ORDER BY day LIMIT 1 OFFSET 2) ELSE refund_due_at END
      WHERE ticket_id=NEW.ticket_id;
    RETURN NEW;
END $$;
CREATE TRIGGER reflect_return_status BEFORE UPDATE OF status ON order_returns FOR EACH ROW EXECUTE FUNCTION return_progress();
CREATE OR REPLACE VIEW provider_differences AS
WITH ledger AS (
    SELECT o.order_no, (p.approved_at AT TIME ZONE 'Asia/Seoul')::date AS day, 'DONE' AS event,
        p.amount AS amount, 1 AS expected, 0 AS actual
    FROM payments p JOIN orders o ON o.id=p.order_id WHERE p.status='APPROVED'
    UNION ALL
    SELECT o.order_no, (r.updated_at AT TIME ZONE 'Asia/Seoul')::date, 'CANCELED', -r.amount, 1, 0
    FROM refunds r JOIN orders o ON o.id=r.order_id WHERE r.status='APPROVED'
    UNION ALL
    SELECT o.order_no,(r.completed_at AT TIME ZONE 'Asia/Seoul')::date,'CANCELED',-r.amount,1,0
    FROM item_refunds r JOIN orders o ON o.id=r.order_id WHERE r.state='APPROVED'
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
