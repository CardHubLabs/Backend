package com.kant.cardhub.operations;

import com.kant.cardhub.catalog.infrastructure.CatalogSearch;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="cardhub.worker.enabled", havingValue="true")
public class DiscoveryWorker {
    private final JdbcTemplate db;
    private final CatalogSearch catalog;
    private final WorkerHealth health;

    @Scheduled(fixedDelayString="PT1M")
    public void fillMissingCounts() {
        health.run("search-count",60,this::fill);
    }

    private int fill() {
        var terms=db.queryForList("""
                select term from discovery_events where kind='SEARCH' and results is null
                group by term order by min(id) limit 10
                """,String.class);
        for(String term:terms) {
            var count=catalog.find(List.of(),null,term,"",null,"",null,false,null,null,"",0,1,null,null,null,null).total();
            db.update("update discovery_events set results=? where kind='SEARCH' and term=? and results is null",count,term);
        }
        return terms.size();
    }
}
