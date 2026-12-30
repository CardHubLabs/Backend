CREATE TABLE psa_records (
    cert varchar(10) PRIMARY KEY CHECK(cert ~ '^[0-9]{6,10}$'), state text NOT NULL DEFAULT 'PENDING',
    subject text, set_name text, issue_year text, grade text, item_status text, checked_at timestamptz,
    next_at timestamptz NOT NULL DEFAULT now(), attempt_id uuid
);
CREATE TABLE psa_budget (day date PRIMARY KEY, calls integer NOT NULL, paused_until timestamptz);
INSERT INTO psa_records(cert) SELECT DISTINCT grading_cert_number FROM listings
 WHERE grading_company='PSA' AND grading_cert_number ~ '^[0-9]{6,10}$' AND status IN ('ACTIVE','RESERVED');
CREATE FUNCTION queue_certificate() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.grading_company='PSA' AND NEW.grading_cert_number ~ '^[0-9]{6,10}$'
          AND NEW.status IN ('ACTIVE','RESERVED') THEN
        INSERT INTO psa_records(cert) VALUES(NEW.grading_cert_number) ON CONFLICT DO NOTHING;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER enqueue_certificate AFTER INSERT OR UPDATE OF grading_cert_number,grading_company,status ON listings
    FOR EACH ROW EXECUTE FUNCTION queue_certificate();
CREATE TABLE psa_review_log (
    listing_id uuid REFERENCES listings, fingerprint text, actor_id uuid NOT NULL REFERENCES users,
    reviewed_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(listing_id,fingerprint)
);
CREATE VIEW psa_comparison AS
WITH checks AS (
    SELECT l.id listing_id,l.seller_id,p.*, l.grading_grade,
        substring(p.grade from '([0-9]+[.]?[0-9]*)$') observed,
        CASE WHEN p.subject IS NULL OR c.name_en IS NULL THEN NULL
             ELSE catalog_key(p.subject) NOT IN (catalog_key(c.name_en),catalog_key(coalesce(v.source_name,c.name_en)))
             END name_diff
    FROM listings l JOIN psa_records p ON p.cert=l.grading_cert_number
    JOIN card_variants v ON v.id=l.card_variant_id JOIN cards c ON c.id=v.card_id
    WHERE l.grading_company='PSA' AND l.status IN ('ACTIVE','RESERVED')
), graded AS (
    SELECT checks.*, CASE WHEN grading_grade='AUTH' THEN upper(grade) NOT LIKE '%AUTH%'
             WHEN observed IS NOT NULL AND grading_grade ~ '^[0-9]+([.][0-9]+)?$'
             THEN observed::numeric<>grading_grade::numeric END grade_diff
    FROM checks
)
SELECT graded.*, CASE WHEN state<>'FOUND' THEN state
    WHEN grade_diff OR name_diff THEN 'MISMATCH'
    WHEN grade_diff IS FALSE AND name_diff IS FALSE THEN 'MATCH' ELSE 'UNAVAILABLE' END result,
    concat_ws('|',cert,state,grading_grade,grade,subject,grade_diff,name_diff) fingerprint
FROM graded;
CREATE VIEW psa_warnings AS
    SELECT v.* FROM psa_comparison v WHERE result IN ('MISMATCH','DEACTIVATED','NOT_FOUND')
    AND NOT EXISTS(SELECT FROM psa_review_log l WHERE l.listing_id=v.listing_id AND l.fingerprint=v.fingerprint);
