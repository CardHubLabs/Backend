package com.kant.cardhub.operations;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="cardhub.worker.enabled",havingValue="true")
public class ItemRefundWorker {
    private final ItemRefundService refunds;
    private final WorkerHealth health;

    @Scheduled(fixedDelayString="PT1M")
    public void reconcile() {
        health.run("item-refunds",120,()->{
            int n=0;
            while (n<5 && refunds.reconcileOne()) n++;
            return n;
        });
    }

    @Scheduled(fixedDelayString="PT5M")
    public void alerts() {
        health.run("refund-deadlines",300,refunds::notifyAdmins);
    }
}
