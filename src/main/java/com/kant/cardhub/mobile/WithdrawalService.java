package com.kant.cardhub.mobile;

import com.kant.cardhub.common.error.*;
import com.kant.cardhub.user.application.UserService;
import com.kant.cardhub.user.domain.UserStatus;
import com.kant.cardhub.user.infrastructure.UserRepository;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class WithdrawalService {
    private final UserRepository users;
    private final UserService accounts;
    private final JdbcTemplate db;
    public record Status(String status,boolean activeTransactions) {}

    @Transactional(readOnly=true)
    public Status status(UUID user) {
        boolean pending=Boolean.TRUE.equals(db.queryForObject(
                "select exists(select from withdrawal_requests where user_id=?)", Boolean.class,user));
        return new Status(pending?"PENDING":"NONE",users.hasActiveTransactions(user));
    }

    @Transactional
    public Status request(UUID user) {
        lock(user);
        if (!users.hasActiveTransactions(user)) {
            accounts.withdraw(user);
            return new Status("COMPLETED",false);
        }
        db.update("insert into withdrawal_requests(user_id) values (?) on conflict do nothing",user);
        return new Status("PENDING",true);
    }

    @Transactional
    public void cancel(UUID user) {
        lock(user);
        db.update("delete from withdrawal_requests where user_id=?",user);
    }

    private void lock(UUID user) {
        users.findByIdForUpdate(user).filter(u->u.getStatus()!=UserStatus.WITHDRAWN)
                .orElseThrow(()->new BusinessException(ErrorCode.USER_NOT_FOUND));
    }

    // Lock the user first, exactly as in cancel(). Recheck the request after acquiring the lock.
    @Transactional
    public boolean completeOne() {
        var ids=db.queryForList("""
            select u.id from withdrawal_requests w join users u on u.id=w.user_id
            where w.next_check<=now() order by w.next_check limit 1 for update of u skip locked
            """,UUID.class);
        if(ids.isEmpty()) return false;
        UUID user=ids.getFirst();
        if(db.update("update withdrawal_requests set next_check=now()+interval '15 minutes' where user_id=?",user)==1
                && !users.hasActiveTransactions(user)) accounts.withdraw(user);
        return true;
    }
}
