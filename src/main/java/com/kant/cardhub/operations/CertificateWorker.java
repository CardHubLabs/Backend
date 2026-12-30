package com.kant.cardhub.operations;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.*;
import tools.jackson.databind.JsonNode;

@Component
@ConditionalOnProperty(name="cardhub.worker.enabled",havingValue="true")
public class CertificateWorker {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final RestClient client;
    private final int limit;
    private record Attempt(UUID id,String cert) {}
    record Result(String status,String name,String set,String year,String grade,String itemStatus) {
        static Result empty(String state) { return new Result(state,null,null,null,null,null); }
    }

    public CertificateWorker(JdbcTemplate db,TransactionTemplate tx,RestClient.Builder builder,
            @Value("${PSA_API_TOKEN:}") String token,@Value("${PSA_DAILY_LIMIT:90}") int limit) {
        this.db=db;
        this.tx=tx;
        this.limit=token.isBlank()?0:Math.max(0,Math.min(limit,100));
        var factory=new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(6));
        this.client=builder.baseUrl("https://api.psacard.com/publicapi").requestFactory(factory)
                .defaultHeaders(h->h.setBearerAuth(token)).build();
    }

    private Attempt claim() {
        var rows=db.queryForList("""
            select cert from psa_records p where next_at<=now() and exists (
                select 1 from listings where grading_company='PSA' and grading_cert_number=p.cert and status in ('ACTIVE','RESERVED'))
            order by checked_at nulls first,next_at,cert limit 1 for update skip locked
            """,String.class);
        if(rows.isEmpty()) return null;
        int reserved=db.update("""
            insert into psa_budget(day,calls) values((now() at time zone 'UTC')::date,1)
            on conflict(day) do update set calls=psa_budget.calls+1
            where psa_budget.calls<? and coalesce(psa_budget.paused_until,'-infinity')<=now()
            """,limit);
        if(reserved==0) return null;
        Attempt task=new Attempt(UUID.randomUUID(),rows.getFirst());
        db.update("update psa_records set next_at=now()+interval '2 minutes',attempt_id=? where cert=?",task.id(),task.cert());
        return task;
    }

    @Scheduled(fixedDelayString="PT20S")
    public void run() {
        if(limit==0) return;
        Attempt task=tx.execute(s->claim());
        if(task==null) return;
        Result result;
        try {
            result=parse(task.cert(),client.get().uri("/cert/GetByCertNumber/{cert}",task.cert()).retrieve().body(JsonNode.class));
        } catch(RestClientResponseException e) {
            int code=e.getStatusCode().value();
            if(code==429 || code==403 || code==401) db.update("""
                update psa_budget set paused_until=now()+interval '1 hour' where day=(now() at time zone 'UTC')::date
                """);
            result=Result.empty("UNAVAILABLE");
        } catch(RestClientException e) {
            result=Result.empty("UNAVAILABLE");
        }
        db.update("""
            update psa_records set state=?,subject=coalesce(?,subject),set_name=coalesce(?,set_name),
                issue_year=coalesce(?,issue_year),grade=coalesce(?,grade),item_status=?,attempt_id=null,checked_at=now(),
                next_at=now()+case when ?='UNAVAILABLE' then interval '1 hour' else interval '24 hours' end
            where cert=? and attempt_id=?
            """,result.status(),result.name(),result.set(),result.year(),result.grade(),result.itemStatus(),
                result.status(),task.cert(),task.id());
    }

    static Result parse(String cert,JsonNode root) {
        if(root==null) return Result.empty("UNAVAILABLE");
        var card=root.path("PSACert");
        if(!cert.equals(card.path("CertNumber").asString(""))) {
            String error=root.path("ServerMessage").asString("").strip();
            return Result.empty(error.matches("(?i)(certificate|cert)( number)? not found[.]?")?"NOT_FOUND":"UNAVAILABLE");
        }
        String status=card.path("ItemStatus").asString("").strip();
        String state=switch(status.toUpperCase(Locale.ROOT)) {
            case "DEACTIVATED","INACTIVE","INVALID" -> "DEACTIVATED";
            case "ACTIVE","VALID","" -> "FOUND";
            default -> "UNAVAILABLE";
        };
        return new Result(state,card.path("Subject").asString(null),card.path("Brand").asString(null),
                card.path("Year").asString(null),card.path("CardGrade").asString(null),status.isEmpty()?null:status);
    }
}
