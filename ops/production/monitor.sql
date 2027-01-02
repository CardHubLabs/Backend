-- Empty result means no outstanding alarms. No identifiers or private values are returned.
\if :{?push}
\else
\set push false
\endif
SELECT 'worker_stale_or_failed',count(*) FROM required_worker_health
 WHERE (name<>'device-push' OR :'push'::boolean) AND (failed>0 OR stale) HAVING count(*)>0
UNION ALL SELECT 'scheduled_reconciliation_failed',count(*) FROM worker_health
 WHERE name IN ('pg-backfill','pg-yesterday') AND
       (failed>0 OR last_ran_at IS NULL OR last_ran_at<now()-3*expected_seconds*interval '1 second') HAVING count(*)>0
UNION ALL SELECT 'push_overdue',count(*) FROM push_outbox
 WHERE status='READY' AND created_at<now()-interval '20 minutes' HAVING count(*)>0
UNION ALL SELECT 'push_failed',count(*) FROM push_outbox
 WHERE status='FAILED' AND created_at>=now()-interval '1 hour' HAVING count(*)>0
UNION ALL SELECT 'apple_revoke_retry',count(*) FROM apple_credentials
 WHERE revoke_after IS NOT NULL AND retries>=3 HAVING count(*)>0
UNION ALL SELECT 'withdrawal_check_overdue',count(*) FROM withdrawal_requests
 WHERE next_check<now()-interval '30 minutes' HAVING count(*)>0
UNION ALL SELECT 'reviews_overdue',count(*) FROM review_reports
 WHERE resolved_at IS NULL AND created_at<now()-interval '24 hours' HAVING count(*)>0
UNION ALL SELECT 'reports_overdue',count(*) FROM support_tickets
 WHERE category in ('LISTING','USER') AND status='OPEN' AND created_at<now()-interval '24 hours' HAVING count(*)>0;
