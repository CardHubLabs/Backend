package com.kant.cardhub.catalog.sync;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Short batches leave committed checkpoints and do not block the application's scheduler. */
@Component
@ConditionalOnProperty(name = "cardhub.worker.enabled", havingValue = "true")
public class TcgdexCatalogWorker {
    private static final Logger log = LoggerFactory.getLogger(TcgdexCatalogWorker.class);
    private static final long LOCK_ID = 0x4341524454434744L;
    private final DataSource dataSource;
    private final TcgdexClient client;
    private final TcgdexCatalogStore store;
    private final int batchSize;
    private final AtomicBoolean pending = new AtomicBoolean();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "tcgdex-catalog-sync");
        thread.setDaemon(true);
        return thread;
    });

    public TcgdexCatalogWorker(DataSource dataSource, TcgdexClient client, TcgdexCatalogStore store,
                               @Value("${cardhub.catalog.tcgdex.batch-size:50}") int batchSize) {
        this.dataSource = dataSource;
        this.client = client;
        this.store = store;
        this.batchSize = Math.clamp(batchSize, 1, 200);
    }

    @Scheduled(initialDelayString = "${cardhub.catalog.tcgdex.initial-delay-ms:60000}",
            fixedDelayString = "${cardhub.catalog.tcgdex.poll-delay-ms:5000}")
    public void poll() {
        if (!pending.compareAndSet(false, true)) return;
        executor.execute(() -> {
            try { executeBatch(); }
            finally { pending.set(false); }
        });
    }

    @PreDestroy
    public void shutdown() { executor.shutdownNow(); }

    private void executeBatch() {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement lock = connection.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
            lock.setLong(1, LOCK_ID);
            try (ResultSet result = lock.executeQuery()) {
                if (!result.next() || !result.getBoolean(1)) return;
            }
            try { processDueTasks(); }
            finally {
                try (PreparedStatement unlock = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                    unlock.setLong(1, LOCK_ID);
                    unlock.execute();
                }
            }
        } catch (Exception e) {
            log.warn("Could not run TCGdex catalog batch", e);
        }
    }

    private void processDueTasks() {
        TcgdexCatalogStore.Task task = store.nextTask();
        if (task == null) return;
        UUID run = store.startRun();
        int fetched = 0, imported = 0, reviews = 0, failures = 0;
        String lastError = null;
        try {
            for (int i = 0; i < batchSize && task != null; i++) {
                try {
                    JsonNode response = switch (task.kind()) {
                        case DISCOVERY -> client.sets(task.language());
                        case SET -> client.set(task.language(), task.id());
                        case CARD -> client.card(task.language(), task.id());
                    };
                    fetched++;
                    var outcome = switch (task.kind()) {
                        case DISCOVERY -> store.applyDiscovery(run, task.language(), response);
                        case SET -> store.applySet(run, task.language(), task.id(), response);
                        case CARD -> store.applyCard(run, task.language(), task.id(), response);
                    };
                    imported += outcome.imported();
                    reviews += outcome.reviews();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failures++;
                    lastError = "Worker interrupted";
                    break;
                } catch (Exception e) {
                    failures++;
                    lastError = task.kind() + " " + task.language() + ":" + task.id() + ": " + e.getMessage();
                    store.failTask(task, e);
                    log.warn("TCGdex task {} {}:{} failed", task.kind(), task.language(), task.id(), e);
                    if (e instanceof TcgdexClient.RateLimitedException) break;
                }
                task = store.nextTask();
            }
        } catch (RuntimeException e) {
            failures++;
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            log.warn("TCGdex batch {} failed", run, e);
        } finally {
            store.finishRun(run, fetched, imported, reviews, failures, lastError);
            log.info("TCGdex batch {} fetched={} imported={} reviews={} failures={}", run, fetched, imported, reviews, failures);
        }
    }
}
