package com.kant.cardhub.user.application;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation=Propagation.MANDATORY)
public class TradeAccess {
    private final JdbcTemplate db;
    private final TradeEligibility eligibility;

    public void lockPair(UUID a, UUID b) {
        String pair = a.compareTo(b)<0 ? a+":"+b : b+":"+a;
        db.queryForList("select pg_advisory_xact_lock(hashtextextended(?,1))",pair);
    }

    public void requireOpen(UUID buyer, UUID seller) {
        requireContact(buyer,seller);
        eligibility.require(buyer,false);
        eligibility.require(seller,true);
    }

    public void requireContact(UUID buyer, UUID seller) {
        lockPair(buyer,seller);
        if (Boolean.TRUE.equals(db.queryForObject("""
                select members_blocked(?,?) or exists(select from withdrawal_requests where user_id in (?,?))
                """,Boolean.class,buyer,seller,buyer,seller)))
            throw new BusinessException(ErrorCode.CONFLICT,"현재 이 거래를 시작할 수 없습니다.");
    }

    public void requireOpen(UUID user) {
        eligibility.require(user,false);
    }
}
