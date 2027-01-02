\if :{?push}
\else
\set push false
\endif
SELECT CASE WHEN bool_and(last_ran_at IS NOT NULL AND last_ran_at >= :'since'::timestamptz
                          AND failed=0 AND NOT stale) THEN 'ready' ELSE 'waiting' END
FROM required_worker_health WHERE name<>'device-push' OR :'push'::boolean;
