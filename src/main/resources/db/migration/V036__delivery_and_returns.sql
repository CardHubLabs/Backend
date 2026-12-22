ALTER TABLE orders ADD COLUMN paid_at timestamptz;
UPDATE orders o SET paid_at=p.approved_at FROM payments p WHERE p.order_id=o.id AND p.status='APPROVED';
ALTER TABLE shipments DROP CONSTRAINT uk_shipments_tracking;
CREATE INDEX idx_shipment_tracking ON shipments(carrier_code,tracking_number);
ALTER TABLE order_returns DROP CONSTRAINT order_returns_status_check;
ALTER TABLE order_returns ADD CHECK(status IN
    ('REQUESTED','APPROVED','SHIPPED','RECEIVED','REJECTED','DISPUTED','CANCELED')),
    ADD COLUMN approved_at timestamptz,
    ADD COLUMN overdue_notified_at timestamptz;
UPDATE order_returns SET approved_at=updated_at WHERE status='APPROVED';
CREATE INDEX idx_returns_deadline ON order_returns(approved_at) WHERE status='APPROVED' AND overdue_notified_at IS NULL;
CREATE TABLE return_actions (
    id uuid PRIMARY KEY, ticket_id uuid NOT NULL REFERENCES order_returns(ticket_id),
    actor_id uuid NOT NULL REFERENCES users, action varchar(32) NOT NULL, reason varchar(500) NOT NULL,
    evidence_id uuid NOT NULL REFERENCES support_evidence, created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_return_actions ON return_actions(ticket_id,created_at);
