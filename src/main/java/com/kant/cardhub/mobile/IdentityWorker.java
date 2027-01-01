package com.kant.cardhub.mobile;

import com.kant.cardhub.auth.application.AppleIdentity;
import com.kant.cardhub.common.security.SensitiveDataCipher;
import com.kant.cardhub.operations.WorkerHealth;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="cardhub.worker.enabled",havingValue="true")
public class IdentityWorker {
    private final JdbcTemplate db;
    private final WithdrawalService withdrawals;
    private final SensitiveDataCipher cipher;
    private final AppleIdentity apple;
    private final WorkerHealth health;

    @Scheduled(fixedDelayString="PT1M")
    public void sweep() {
        health.run("mobile-identity",300,()->{
            db.update("delete from mobile_grants where expires_at<now()");
            db.update("delete from push_outbox where created_at<now()-interval '30 days'");
            db.update("""
                delete from push_devices d where not exists(
                    select from auth_sessions s where s.user_id=d.user_id and s.family_id=d.family_id
                    and s.revoked_at is null and s.expires_at>now())
                """);
            int n=0;
            while(n<25 && withdrawals.completeOne()) n++;
            return n;
        });
        health.run("apple-revocation",300,()->{
            int n=0;
            while(n<5 && revokeOne()) n++;
            return n;
        });
    }

    public boolean revokeOne() {
        var rows=db.queryForList("""
            update apple_credentials set retries=retries+1,
                revoke_after=now()+least(720,5*(1<<least(8,retries)))*interval '1 minute'
             where user_id=(select user_id from apple_credentials where revoke_after<=now()
                            order by revoke_after limit 1 for update skip locked)
             returning user_id,ciphertext,key_version
            """);
        if (rows.isEmpty()) return false;
        var row=rows.getFirst();
        try {
            if(!apple.enabled()) throw new IllegalStateException();
            apple.revoke(cipher.decrypt(new SensitiveDataCipher.EncryptedValue(
                    (String)row.get("ciphertext"),(String)row.get("key_version"))));
        } catch(RuntimeException ignored) {
            throw new IllegalStateException("Apple authorization revocation pending");
        }
        db.update("delete from apple_credentials where user_id=? and ciphertext=?",row.get("user_id"),row.get("ciphertext"));
        return true;
    }
}
