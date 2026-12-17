package com.kant.cardhub.storage.infrastructure;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Gauge;
@Component
public class PhotoStorageMetrics {
 public PhotoStorageMetrics(JdbcTemplate jdbc,MeterRegistry metrics){
  Gauge.builder("cardhub.photos.stored_original_bytes",jdbc,j->j.queryForObject("SELECT coalesce(sum(file_size),0) FROM upload_sessions WHERE status IN ('VERIFIED','ATTACHED')",Double.class)).register(metrics);
  Gauge.builder("cardhub.photos.stored_original_count",jdbc,j->j.queryForObject("SELECT count(*) FROM upload_sessions WHERE status IN ('VERIFIED','ATTACHED')",Double.class)).register(metrics);
 }
}
