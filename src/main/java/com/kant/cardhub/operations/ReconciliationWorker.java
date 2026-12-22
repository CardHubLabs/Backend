package com.kant.cardhub.operations;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Clock;
import java.time.LocalDate;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name={"cardhub.worker.enabled","cardhub.reconciliation.enabled"},havingValue="true")
public class ReconciliationWorker {
    private final ReconciliationService service;
    private final Clock clock;
    private final org.springframework.jdbc.core.JdbcTemplate db;

    @Scheduled(cron="0 45 3-23/2 * * *",zone="Asia/Seoul")
    public void retryMissingDays() {
        // Limit backfill to keep the worker responsive during prolonged provider outages.
        for (var day:db.queryForList("select day from missing_provider_days order by day limit 3",LocalDate.class))
            service.sync(day,null);
    }

    @Scheduled(cron="0 15 3 * * *",zone="Asia/Seoul")
    public void yesterday() {
        service.sync(LocalDate.now(clock.withZone(ReconciliationService.SEOUL)).minusDays(1),null);
    }
}
