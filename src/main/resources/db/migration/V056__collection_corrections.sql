-- Holdings corrections never update the evidence for the original sale.
CREATE TABLE holding_corrections(
    id uuid PRIMARY KEY, owner_id uuid NOT NULL REFERENCES users, item_id uuid NOT NULL REFERENCES order_items,
    action text NOT NULL CHECK(action IN ('REGRADE','REMOVE')), company varchar(10), grade varchar(10),
    label varchar(50), created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK((action='REGRADE' AND company IS NOT NULL AND grade IS NOT NULL)
       OR (action='REMOVE' AND company IS NULL AND grade IS NULL AND label IS NULL))
);
CREATE INDEX holding_item_history ON holding_corrections(item_id,owner_id,created_at);
