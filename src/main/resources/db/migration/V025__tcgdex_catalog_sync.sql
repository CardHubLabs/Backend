ALTER TABLE card_variants DROP CONSTRAINT ck_card_variants_print_type;
ALTER TABLE card_variants ADD CONSTRAINT ck_card_variants_print_type
    CHECK (print_type IN ('NORMAL', 'HOLO', 'REVERSE_HOLO', 'UNKNOWN'));

CREATE TABLE tcgdex_discovery (
    language VARCHAR(2) PRIMARY KEY CHECK (language IN ('EN', 'JA')),
    next_scan_at TIMESTAMPTZ NOT NULL,
    failures INTEGER NOT NULL DEFAULT 0,
    last_error TEXT
);
INSERT INTO tcgdex_discovery(language, next_scan_at) VALUES ('EN', CURRENT_TIMESTAMP), ('JA', CURRENT_TIMESTAMP);

CREATE TABLE tcgdex_control (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    next_request_at TIMESTAMPTZ NOT NULL
);
INSERT INTO tcgdex_control(id, next_request_at) VALUES (1, CURRENT_TIMESTAMP);

CREATE TABLE tcgdex_sets (
    language VARCHAR(2) NOT NULL CHECK (language IN ('EN', 'JA')),
    source_id VARCHAR(200) NOT NULL,
    name VARCHAR(150) NOT NULL,
    card_set_id UUID REFERENCES card_sets(id),
    next_scan_at TIMESTAMPTZ NOT NULL,
    failures INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    is_digital BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (language, source_id),
    UNIQUE (card_set_id)
);
CREATE INDEX idx_tcgdex_sets_due ON tcgdex_sets(next_scan_at) WHERE is_digital = FALSE;

CREATE TABLE tcgdex_cards (
    language VARCHAR(2) NOT NULL,
    source_id VARCHAR(200) NOT NULL,
    set_source_id VARCHAR(200) NOT NULL,
    brief_hash VARCHAR(64) NOT NULL,
    card_id UUID REFERENCES cards(id),
    next_fetch_at TIMESTAMPTZ NOT NULL,
    failures INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    PRIMARY KEY (language, source_id),
    FOREIGN KEY (language, set_source_id) REFERENCES tcgdex_sets(language, source_id),
    UNIQUE (card_id)
);
CREATE INDEX idx_tcgdex_cards_due ON tcgdex_cards(next_fetch_at);
