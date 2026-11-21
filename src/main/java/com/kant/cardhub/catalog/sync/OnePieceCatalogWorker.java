package com.kant.cardhub.catalog.sync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@ConditionalOnProperty(name = "cardhub.worker.enabled", havingValue = "true")
public class OnePieceCatalogWorker {
    private static final Logger log = LoggerFactory.getLogger(OnePieceCatalogWorker.class);
    // A dedicated session lock prevents concurrent syncs across worker processes without holding a transaction open.
    private static final long LOCK_ID = 0x434152444f50434cL;
    private final DataSource dataSource;
    private final OnePieceSourceClient source;
    private final OnePieceCatalogStore store;
    private final ObjectMapper mapper;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "one-piece-catalog-sync");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean pending = new AtomicBoolean();

    public OnePieceCatalogWorker(DataSource dataSource, OnePieceSourceClient source, OnePieceCatalogStore store, ObjectMapper mapper) {
        this.dataSource = dataSource;
        this.source = source;
        this.store = store;
        this.mapper = mapper;
    }

    @Scheduled(cron = "${cardhub.catalog.one-piece.cron:0 0 3 * * *}", zone = "Asia/Seoul")
    public void daily() { submit(false); }

    @Scheduled(initialDelayString = "${cardhub.catalog.one-piece.initial-delay-ms:60000}", fixedDelay = 3600000)
    public void initializeIfNeeded() { submit(true); }

    private void submit(boolean onlyIfMissing) {
        if (!pending.compareAndSet(false, true)) return;
        executor.execute(() -> {
            try { run(onlyIfMissing); }
            finally { pending.set(false); }
        });
    }

    @PreDestroy
    public void shutdown() { executor.shutdownNow(); }

    private void run(boolean onlyIfMissing) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement lock = connection.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
            lock.setLong(1, LOCK_ID);
            try (ResultSet result = lock.executeQuery()) {
                if (!result.next() || !result.getBoolean(1)) return;
            }
            try {
                if (onlyIfMissing && store.hasCompletedRun()) return;
                UUID run = store.start();
                try {
                    var snapshot = source.fetch();
                    var prepared = OnePieceSnapshot.prepare(snapshot, mapper);
                    int count = store.apply(run, snapshot, prepared);
                    log.info("One Piece catalog sync {} imported {} of {} rows, {} initial review records", run, count, snapshot.rows().size(), prepared.reviews().size());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    store.fail(run, e);
                    log.warn("One Piece catalog sync {} interrupted", run, e);
                } catch (Exception e) {
                    store.fail(run, e);
                    log.warn("One Piece catalog sync {} failed; existing catalog was retained", run, e);
                }
            } finally {
                try (PreparedStatement unlock = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                    unlock.setLong(1, LOCK_ID);
                    unlock.execute();
                }
            }
        } catch (Exception e) {
            log.warn("Could not start One Piece catalog sync", e);
        }
    }
}
