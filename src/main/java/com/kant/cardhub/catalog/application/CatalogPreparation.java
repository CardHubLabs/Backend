package com.kant.cardhub.catalog.application;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.sql.Timestamp;
import java.util.UUID;

@Service
public class CatalogPreparation {
    private final JdbcTemplate jdbc;private final Clock clock;private final MeterRegistry metrics;
    public CatalogPreparation(JdbcTemplate jdbc,Clock clock,MeterRegistry metrics){this.jdbc=jdbc;this.clock=clock;this.metrics=metrics;}
    @Transactional
    public void prepare(UUID card,boolean force) {
        Timestamp now=Timestamp.from(clock.instant());
        jdbc.update("INSERT INTO catalog_interest(card_id,viewed_at) VALUES(?,?) ON CONFLICT(card_id) DO UPDATE SET viewed_at=EXCLUDED.viewed_at",card,now);
        int requested=jdbc.update("""
            UPDATE tcgdex_cards SET next_fetch_at=CASE WHEN requested THEN next_fetch_at ELSE LEAST(next_fetch_at,?) END, requested=true WHERE card_id=?
             AND (details_fetched_at IS NULL OR details_fetched_at<?
                  OR (? AND EXISTS(SELECT 1 FROM cards WHERE id=tcgdex_cards.card_id AND detail_status='REVIEW')))
             AND (? OR EXISTS(SELECT 1 FROM cards WHERE id=? AND detail_status<>'REVIEW'))
            """,now,card,Timestamp.from(clock.instant().minus(Duration.ofDays(1))),force,force,card);
        if(requested>0)jdbc.update("UPDATE cards SET detail_status='PENDING' WHERE id=? AND detail_status IN ('INDEXED','REVIEW')",card);
        else metrics.counter("cardhub.catalog.cache_hits").increment();
    }
}
