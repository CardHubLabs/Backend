package com.kant.cardhub.operations;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="cardhub.worker.enabled",havingValue="true")
public class PrivacyWorker {
    private final JdbcTemplate db;
    private final WorkerHealth health;
    @Value("${FOIL_EVIDENCE_RETENTION_DAYS:0}") private int days;

    @Scheduled(fixedDelayString="PT1H")
    public void cleanup() {
        health.run("privacy-cleanup",3600,()->db.update("""
            update identity_verifications set status='EXPIRED',challenge_hash=null
            where (status='PENDING' and expires_at<=now()) or (status='VERIFIED' and valid_until<=now())
            """)+purge(days));
    }

    // Zero leaves the destructive step off until the operator has approved a retention policy.
    int purge(int retentionDays) {
        if (retentionDays<=0) return 0;
        return db.update("""
            with eligible as (
              select t.id from support_tickets t left join orders o on o.id=t.order_id
              left join business_orders b on b.order_id=o.id
              where t.status='RESOLVED' and t.resolved_at<now()-make_interval(days=>?)
                and (t.order_id is null or (
                    o.status in ('REFUNDED','CANCELLED','CONFIRMED')
                    and (b.order_id is null or b.withdraw_until<=now() or o.status='REFUNDED')
                    and not exists(select from support_tickets where order_id=o.id and status='OPEN')
                    and not exists(select from order_returns where order_id=o.id
                          and status in ('REQUESTED','APPROVED','SHIPPED','DISPUTED'))
                    and not exists(select from item_refunds where order_id=o.id and
                        (state in ('REQUESTED','PROCESSING','UNKNOWN') or (recovery_due>0 and recovered_at is null)))
                    and not exists(select from settlements where order_id=o.id
                        and status in ('SCHEDULED','HELD','RECOVERY_REQUIRED'))
                ))
                and exists(select from support_evidence where ticket_id=t.id and purged_at is null)
              order by t.resolved_at limit 100 for update of t skip locked
            )
            update support_evidence set content=null,purged_at=now()
            where ticket_id in (select id from eligible) and purged_at is null
            """,retentionDays);
    }
}
