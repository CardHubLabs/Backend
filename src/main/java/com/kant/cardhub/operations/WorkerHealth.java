package com.kant.cardhub.operations;

import java.util.function.IntSupplier;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class WorkerHealth {
    private final JdbcTemplate db;

    public int run(String task,long intervalSeconds,IntSupplier operation) {
        int completed=0,failed=1;
        try {
            completed=operation.getAsInt();
            failed=0;
            return completed;
        } finally {
            db.update("""
                insert into worker_health(name,expected_seconds,last_ran_at,processed,failed) values (?,?,now(),?,?)
                on conflict(name) do update set expected_seconds=excluded.expected_seconds,
                    last_ran_at=now(),processed=excluded.processed,failed=excluded.failed
                """,task,intervalSeconds,completed,failed);
        }
    }
}
