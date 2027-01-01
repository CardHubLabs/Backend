SELECT count(*) FROM worker_health
WHERE name IN ('item-refunds','refund-deadlines','mobile-identity','apple-revocation') AND last_ran_at >= :'since'::timestamptz AND failed=0;
