package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.payment.infrastructure.TossPaymentProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
@RequiredArgsConstructor
public class ReconciliationService {
    static final ZoneId SEOUL=ZoneId.of("Asia/Seoul");
    private final JdbcTemplate db;
    private final MarketAudit audit;
    private final TransactionTemplate tx;
    private final TossPaymentProperties properties;
    private final SettlementService settlements;
    private final Clock clock;

    public record Event(String transactionKey, String orderId, String currency, long amount,
                        String status, OffsetDateTime transactionAt) {}
    public record Difference(String orderNo, UUID orderId, String event, long expectedCount, long actualCount,
                             long expectedAmount, long actualAmount) {}
    public record Report(LocalDate day, boolean synced, Instant checkedAt, Integer transactionCount,
                         List<Difference> differences) {}

    public Report report(LocalDate day) {
        return db.query("select * from reconciliation_days where day=?", (r,n) ->
                new Report(day,true,r.getTimestamp("checked_at").toInstant(),r.getInt("transaction_count"),
                        differences(day)),day).stream().findFirst().orElse(new Report(day,false,null,null,List.of()));
    }

    private List<Difference> differences(LocalDate day) {
        return db.query("select * from provider_differences where day=? order by order_no,event",
                (r,n)->new Difference(r.getString("order_no"),r.getObject("order_id",UUID.class),r.getString("event"),
                        r.getLong("expected_count"),r.getLong("actual_count"),r.getLong("expected_amount"),
                        r.getLong("actual_amount")),day);
    }

    public Report sync(LocalDate day, UUID actor) {
        if (!day.isBefore(LocalDate.now(clock.withZone(SEOUL)))) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        if (!"toss".equals(properties.provider())) throw new BusinessException(ErrorCode.CONFLICT,"Toss 설정이 필요합니다.");
        var factory=new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(properties.connectTimeout()).build());
        factory.setReadTimeout(Duration.ofSeconds(75));
        RestClient client=RestClient.builder().baseUrl(properties.baseUrl()).requestFactory(factory)
                .defaultHeaders(h->h.setBasicAuth(properties.secretKey(),"")).build();
        // Fetch every page before replacing any previously verified snapshot.
        var events=fetch(client,day);
        return replace(day,events,actor);
    }

    static List<Event> fetch(RestClient client, LocalDate day) {
        var fmt=DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
        Map<String,Event> events=new LinkedHashMap<>();
        String after=null;
        for (int page=0;page<1000;page++) {
            String cursor=after;
            Event[] batch=client.get().uri(b->b.path("/v1/transactions")
                    .queryParam("startDate",fmt.format(day.atStartOfDay()))
                    .queryParam("endDate",fmt.format(day.plusDays(1).atStartOfDay()))
                    .queryParam("limit",1000).queryParamIfPresent("startingAfter",Optional.ofNullable(cursor))
                    .build()).retrieve().body(Event[].class);
            if (batch==null) throw new IllegalStateException("Empty transaction response");
            for (Event e:batch) {
                if (e.transactionKey()==null || e.transactionKey().isBlank() || e.orderId()==null
                        || !"KRW".equals(e.currency()) || e.status()==null || e.transactionAt()==null
                        || e.amount()==0 || e.amount()==Long.MIN_VALUE)
                    throw new IllegalStateException("Invalid transaction response");
                var at=e.transactionAt().atZoneSameInstant(SEOUL);
                if (at.equals(day.plusDays(1).atStartOfDay(SEOUL))) continue;
                if (!day.equals(at.toLocalDate()) || events.putIfAbsent(e.transactionKey(),e)!=null)
                    throw new IllegalStateException("Out-of-range or duplicate transaction");
            }
            if (batch.length<1000) return List.copyOf(events.values());
            after=batch[batch.length-1].transactionKey();
            if (after.equals(cursor)) throw new IllegalStateException("Repeated cursor");
        }
        throw new IllegalStateException("Transaction page limit exceeded");
    }

    Report replace(LocalDate day, List<Event> events, UUID actor) {
        return tx.execute(status->{
            db.queryForObject("select 1 from pg_advisory_xact_lock(314,?)",Integer.class,Math.toIntExact(day.toEpochDay()));
            db.update("delete from provider_transactions where occurred_at>=? and occurred_at<?",
                    Timestamp.from(day.atStartOfDay(SEOUL).toInstant()),Timestamp.from(day.plusDays(1).atStartOfDay(SEOUL).toInstant()));
            db.batchUpdate("""
                insert into provider_transactions(transaction_key,order_no,amount,status,occurred_at) values(?,?,?,?,?)
                """,events,500,(p,e)->{
                p.setString(1,e.transactionKey());
                p.setString(2,e.orderId());
                p.setLong(3,java.util.Set.of("CANCELED","PARTIAL_CANCELED").contains(e.status())?-Math.abs(e.amount()):e.amount());
                p.setString(4,"PARTIAL_CANCELED".equals(e.status())?"CANCELED":e.status());
                p.setTimestamp(5,Timestamp.from(e.transactionAt().toInstant()));
            });
            db.update("""
                insert into reconciliation_days(day,checked_at,transaction_count) values(?,now(),?)
                on conflict(day) do update set checked_at=now(),transaction_count=excluded.transaction_count
                """,day,events.size());
            var result=report(day);
            result.differences().stream().map(Difference::orderId).filter(Objects::nonNull).distinct().sorted()
                    .forEach(id->{
                        db.queryForObject("select status from orders where id=? for update",String.class,id);
                        settlements.freeze(id,"PG_MISMATCH");
                    });
            if (actor!=null) audit.record(actor,"RECONCILIATION",actor,day.toString());
            return result;
        });
    }
}
