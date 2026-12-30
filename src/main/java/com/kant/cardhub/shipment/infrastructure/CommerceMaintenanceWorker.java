package com.kant.cardhub.shipment.infrastructure;

import com.kant.cardhub.order.application.OrderExpiryService;
import com.kant.cardhub.payment.application.PaymentApplicationService;
import com.kant.cardhub.payment.application.RefundProcessingService;
import com.kant.cardhub.shipment.application.ShipmentAutoConfirmationService;
import com.kant.cardhub.shipment.application.ShipmentTrackingService;
import com.kant.cardhub.shipment.application.ShippingCarrierCatalogSyncService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.function.Consumer;

@Component
@ConditionalOnProperty(name = "cardhub.worker.enabled", havingValue = "true")
public class CommerceMaintenanceWorker {

    private static final Logger log = LoggerFactory.getLogger(CommerceMaintenanceWorker.class);
    private static final int BATCH_SIZE = 100;

    private final org.springframework.jdbc.core.JdbcTemplate db;
    private final org.springframework.core.env.Environment env;
    private final OrderExpiryService orderExpiryService;
    private final PaymentApplicationService paymentService;
    private final RefundProcessingService refundService;
    private final ShipmentTrackingService trackingService;
    private final ShipmentAutoConfirmationService autoConfirmationService;
    private final ShippingCarrierCatalogSyncService carrierCatalogSyncService;

    public CommerceMaintenanceWorker(
            org.springframework.jdbc.core.JdbcTemplate db,org.springframework.core.env.Environment env,
            OrderExpiryService orderExpiryService,
            PaymentApplicationService paymentService,
            RefundProcessingService refundService,
            ShipmentTrackingService trackingService,
            ShipmentAutoConfirmationService autoConfirmationService,
            ShippingCarrierCatalogSyncService carrierCatalogSyncService
    ) {
        this.db=db;
        this.env=env;
        this.orderExpiryService = orderExpiryService;
        this.paymentService = paymentService;
        this.refundService = refundService;
        this.trackingService = trackingService;
        this.autoConfirmationService = autoConfirmationService;
        this.carrierCatalogSyncService = carrierCatalogSyncService;
    }

    @Scheduled(fixedDelayString = "${cardhub.worker.order-expiry-delay:5000}")
    public void expireOrders() {
        forEachSafely("order-expiry", () -> orderExpiryService.findExpired(BATCH_SIZE), orderExpiryService::expireOne);
    }

    @Scheduled(fixedDelayString = "${cardhub.worker.payment-reconcile-delay:30000}")
    public void reconcilePayments() {
        forEachSafely("payment-reconcile", () -> paymentService.findUnknown(BATCH_SIZE), paymentService::reconcile);
    }

    @Scheduled(fixedDelayString = "${cardhub.worker.refund-reconcile-delay:30000}")
    public void reconcileRefunds() {
        forEachSafely("refund-reconcile", () -> refundService.findRecoverable(BATCH_SIZE), refundService::recover);
    }

    @Scheduled(fixedDelayString = "${cardhub.worker.shipment-tracking-delay:60000}")
    public void trackShipments() {
        forEachSafely("shipment-track", () -> trackingService.findDue(BATCH_SIZE), trackingService::pollOrFail);
    }

    @Scheduled(fixedDelayString = "${cardhub.worker.auto-confirm-delay:60000}")
    public void processAutoConfirmation() {
        forEachSafely("auto-confirm-notice", () -> autoConfirmationService.findNoticeDue(BATCH_SIZE),
                autoConfirmationService::sendNotice);
        forEachSafely("auto-confirm", () -> autoConfirmationService.findAutoConfirmDue(BATCH_SIZE),
                autoConfirmationService::autoConfirm);
    }

    @Scheduled(
            initialDelayString = "${cardhub.worker.carrier-sync-initial-delay:10000}",
            fixedDelayString = "${cardhub.worker.carrier-sync-delay:86400000}"
    )
    public void synchronizeCarriers() {
        try {
            int count = carrierCatalogSyncService.synchronize();
            log.info("Shipping carrier catalogue synchronized count={}", count);
        } catch (RuntimeException failure) {
            log.warn("Shipping carrier catalogue sync failed; keeping last successful data", failure);
        }
    }

    private void forEachSafely(String task, java.util.function.Supplier<Iterable<UUID>> load, Consumer<UUID> operation) {
        int processed=0,failed=0;
        try {
            for(UUID id:load.get()) {
                try { operation.accept(id); processed++; }
                catch(RuntimeException failure) {
                    failed++;
                    log.warn("Commerce worker task={} target={} failed",task,id,failure);
                }
            }
        } catch(RuntimeException failure) {
            failed++;
            log.warn("Commerce worker task={} failed loading work",task,failure);
        } finally {
            String property=switch(task) {
                case "auto-confirm-notice" -> "auto-confirm";
                case "shipment-track" -> "shipment-tracking";
                default -> task;
            };
            int fallback=task.equals("order-expiry")?5000:task.endsWith("reconcile")?30000:60000;
            String delay=env.getProperty("cardhub.worker."+property+"-delay",Integer.toString(fallback));
            var period=org.springframework.boot.convert.DurationStyle.detectAndParse(delay);
            db.update("update worker_health set last_ran_at=now(),processed=?,failed=?,expected_seconds=? where name=?",
                    processed,failed,Math.max(1,period.toSeconds()),task);
        }
    }
}
