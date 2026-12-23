CREATE TABLE paused_listing_events (
    listing_id uuid PRIMARY KEY REFERENCES listings ON DELETE CASCADE,
    previous_price bigint
);
