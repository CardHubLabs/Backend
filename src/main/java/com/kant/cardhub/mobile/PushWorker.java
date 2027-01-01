package com.kant.cardhub.mobile;

import com.kant.cardhub.common.security.SensitiveDataCipher;
import com.kant.cardhub.operations.WorkerHealth;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnExpression("${cardhub.worker.enabled:false} and ${cardhub.push.enabled:false}")
public class PushWorker {
    private final JdbcTemplate db;
    private final PushGateway gateway;
    private final SensitiveDataCipher cipher;
    private final WorkerHealth health;

    @Scheduled(fixedDelayString="PT5S")
    public void dispatch() {
        health.run("device-push",120,()->{
            int n=0;
            while(n<20 && sendOne()) n++;
            return n;
        });
    }

    // Claim a short lease in autocommit. No database lock is held during network I/O.
    public boolean sendOne() {
        var jobs=db.queryForList("""
            update push_outbox q set attempts=attempts+1,next_attempt=now()+interval '2 minutes'
             where id=(select id from push_outbox where status='READY' and next_attempt<=now()
                       order by next_attempt,id limit 1 for update skip locked)
            returning id,attempts
            """);
        if(jobs.isEmpty()) return false;
        long id=(Long)jobs.getFirst().get("id");
        int attempt=(Integer)jobs.getFirst().get("attempts");
        var rows=db.queryForList("""
            select d.id,d.ciphertext,d.token_hash,d.key_version,n.id as notification,n.type,n.reference_type,n.reference_id
              from push_outbox q join notifications n on n.id=q.notification_id
              join push_devices d on d.id=q.device_id and d.user_id=n.user_id
              join auth_sessions s on s.family_id=d.family_id and s.user_id=d.user_id
             where q.id=? and s.revoked_at is null and s.expires_at>now() and push_enabled(n.user_id,n.type)
              and n.read_at is null and q.created_at>now()-interval '1 day'
            """,id);
        if (rows.isEmpty()) {
            db.update("update push_outbox set status='SKIPPED' where id=? and attempts=?",id,attempt);
            return true;
        }
        var row=rows.getFirst();
        var data=Map.of("notificationId",row.get("notification").toString(),"type",row.get("type").toString(),
                "referenceType",Objects.toString(row.get("reference_type"),""),"referenceId",Objects.toString(row.get("reference_id"),""));
        PushGateway.Result result;
        try {
            String token=cipher.decrypt(new SensitiveDataCipher.EncryptedValue(
                    (String)row.get("ciphertext"),(String)row.get("key_version")));
            result=gateway.send(token,data);
        } catch(RuntimeException failure){result=PushGateway.Result.RETRY;}
        if(result==PushGateway.Result.UNREGISTERED) {
            db.update("delete from push_devices where id=? and token_hash=?",row.get("id"),row.get("token_hash"));
        }
        String status=switch(result) {
            case SENT -> "SENT";
            case REJECTED -> "FAILED";
            default -> attempt>=6?"FAILED":"READY";
        };
        db.update("""
            update push_outbox set status=?,last_error=?,next_attempt=now()+make_interval(mins=>?)
            where id=? and attempts=? and status='READY'
            """,status,"SENT".equals(status)?null:result.name(),1<<Math.min(attempt-1,5),id,attempt);
        return true;
    }
}
