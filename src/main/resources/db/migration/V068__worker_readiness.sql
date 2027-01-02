-- Always include missing jobs. Device push is only expected when the worker is configured for it.
create view required_worker_health as
select r.name,coalesce(h.expected_seconds,r.seconds) as expected_seconds,h.last_ran_at,
       coalesce(h.failed,0) as failed,coalesce(h.processed,0) as processed,
       h.last_ran_at is null or h.last_ran_at < now()-greatest(60,3*coalesce(h.expected_seconds,r.seconds))
           *interval '1 second' as stale
from (values ('order-expiry',5),('payment-reconcile',30),('refund-reconcile',30),('shipment-track',60),
             ('auto-confirm-notice',60),('auto-confirm',60),('offer-expiry',60),('search-count',60),
             ('item-refunds',120),('refund-deadlines',300),('mobile-identity',300),('apple-revocation',300),
             ('privacy-cleanup',3600),('ad-retention',3600),('device-push',120)) r(name,seconds)
left join worker_health h using(name);
