-- No account, session, address or user agent column.
CREATE TABLE discovery_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    device bytea NOT NULL, kind varchar(24) NOT NULL, target uuid,
    term varchar(80), results integer, pick_rank integer, fields text,
    received_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX event_budget ON discovery_events(device,received_at DESC);
CREATE INDEX event_count ON discovery_events(kind,received_at,target);
CREATE INDEX event_missing ON discovery_events(term) WHERE kind='SEARCH' AND results IS NULL;
CREATE INDEX event_age ON discovery_events(received_at);
CREATE VIEW card_interest AS SELECT target AS card_id,
    count(*) FILTER(WHERE kind='CARD_VIEW' AND received_at>=now()-interval '7 days') views7d,
    count(*) FILTER(WHERE kind='CARD_VIEW') views30d,
    count(*) FILTER(WHERE kind='WATCH_ADD') watches30d
    FROM discovery_events WHERE kind IN ('CARD_VIEW','WATCH_ADD') AND received_at>=now()-interval '30 days'
    GROUP BY target;
