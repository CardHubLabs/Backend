package com.kant.cardhub;

import org.springframework.jdbc.core.JdbcTemplate;
import java.util.UUID;

public final class SellerFixture {
    private SellerFixture() {}

    public static void verified(JdbcTemplate db, UUID seller) {
        db.update("""
            insert into seller_profiles(user_id,seller_type,phone_ciphertext,email_ciphertext,key_version,
            verification_id,requested_at,verified_at) values(?,'INDIVIDUAL','fixture','fixture','test',?,now(),now())
            """, seller, UUID.randomUUID());
        db.update("""
            insert into payout_accounts(id,seller_id,bank,account_ciphertext,holder_ciphertext,key_version,last_four,
            created_at,verified_at) values(?,?,'Test','fixture','fixture','test','0000',now(),now())
            """, UUID.randomUUID(), seller);
    }
}
