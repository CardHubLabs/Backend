package com.kant.cardhub.advertising;

import com.kant.cardhub.operations.WorkerHealth;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="cardhub.worker.enabled",havingValue="true")
public class AdRetentionWorker {
    private final JdbcTemplate db;
    private final WorkerHealth health;

    @Scheduled(fixedDelayString="PT1H")
    public void cleanup() {
        health.run("ad-retention",3600,()->db.update("""
            delete from ad_deliveries where issued_at<now()-interval '30 days'
            """) + db.update("""
            delete from ad_creatives m where created_at<now()-interval '30 days'
              and not exists(select from ad_campaigns where m.id in (desktop_id,mobile_id))
              and not exists(select from ad_campaign_history where m.id::text in
                      (snapshot->>'desktop_id',snapshot->>'mobile_id'))
            """));
    }
}
