ALTER TABLE refunds ADD COLUMN requested_at timestamptz,
    ADD COLUMN processing_count integer NOT NULL DEFAULT 0,
    ADD COLUMN manual_review_required boolean NOT NULL DEFAULT false;
UPDATE refunds SET requested_at = CASE WHEN attempt=1 THEN created_at ELSE updated_at END;
ALTER TABLE refunds ALTER COLUMN requested_at SET NOT NULL, ALTER COLUMN requested_at SET DEFAULT now();
CREATE INDEX idx_recoverable_refunds ON refunds(updated_at,id)
    WHERE NOT manual_review_required AND status IN ('REQUESTED','PROCESSING','UNKNOWN');
