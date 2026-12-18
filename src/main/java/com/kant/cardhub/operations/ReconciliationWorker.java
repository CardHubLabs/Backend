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

    @Scheduled(cron="0 15 3 * * *",zone="Asia/Seoul")
    public void yesterday() {
        service.sync(LocalDate.now(clock.withZone(ReconciliationService.SEOUL)).minusDays(1),null);
    }
}
