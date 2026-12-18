ALTER TABLE card_variants DROP CONSTRAINT ck_card_variants_version_type;
-- DON!! printings do not necessarily have a printed card number.
ALTER TABLE cards ALTER COLUMN card_number DROP NOT NULL;
ALTER TABLE card_variants DROP CONSTRAINT ck_card_variants_print_type;
ALTER TABLE card_variants ADD CONSTRAINT ck_card_variants_version_type
    CHECK (version_type IN ('NORMAL', 'PROMO', 'MANGA', 'PARALLEL', 'UNKNOWN'));
ALTER TABLE card_variants ADD CONSTRAINT ck_card_variants_print_type
    CHECK (print_type IN ('NORMAL', 'HOLO', 'UNKNOWN'));
ALTER TABLE card_variants ADD COLUMN source_image_id VARCHAR(255);
ALTER TABLE card_variants ADD COLUMN effect TEXT;
ALTER TABLE card_variants ADD COLUMN game_attributes TEXT;

CREATE TABLE catalog_source_variants (
    source VARCHAR(30) NOT NULL,
    source_key VARCHAR(500) NOT NULL,
    variant_id UUID NOT NULL REFERENCES card_variants(id),
    source_name VARCHAR(500) NOT NULL,
    PRIMARY KEY (source, source_key),
    UNIQUE (source, variant_id)
);

CREATE TABLE catalog_sync_runs (
    id UUID PRIMARY KEY,
    source VARCHAR(30) NOT NULL,
    started_at TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ,
    status VARCHAR(20) NOT NULL,
    fetched_count INTEGER NOT NULL DEFAULT 0,
    imported_count INTEGER NOT NULL DEFAULT 0,
    review_count INTEGER NOT NULL DEFAULT 0,
    error TEXT
);

CREATE TABLE catalog_sync_reviews (
    id UUID PRIMARY KEY,
    run_id UUID NOT NULL REFERENCES catalog_sync_runs(id),
    source_key VARCHAR(500),
    reason TEXT NOT NULL,
    payload TEXT NOT NULL
);
CREATE INDEX idx_catalog_sync_runs_source_started ON catalog_sync_runs(source, started_at DESC);
CREATE INDEX idx_catalog_sync_reviews_run ON catalog_sync_reviews(run_id);
