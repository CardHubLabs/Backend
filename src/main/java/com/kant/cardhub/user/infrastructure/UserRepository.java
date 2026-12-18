package com.kant.cardhub.user.infrastructure;

import com.kant.cardhub.user.domain.User;
import com.kant.cardhub.user.domain.UserStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

import java.util.UUID;

public interface UserRepository extends JpaRepository<User, UUID> {

    @org.springframework.data.jpa.repository.Modifying
    @Query(value="""
        insert into terms_acceptances(user_id,terms_version,accepted_at) values (:id,:version,:accepted)
        on conflict do nothing
        """,nativeQuery=true)
    void acceptTerms(UUID id, String version, java.time.Instant accepted);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select user from User user where user.id = :userId")
    java.util.Optional<User> findByIdForUpdate(@Param("userId") UUID userId);

    @Query("select user.status from User user where user.id = :userId")
    java.util.Optional<UserStatus> findStatusById(@Param("userId") UUID userId);

    @Query("""
            select case when user.birthDate is not null and user.termsAgreedAt is not null
                        then true else false end
              from User user
             where user.id = :userId
            """)
    java.util.Optional<Boolean> findOnboardingCompletedById(@Param("userId") UUID userId);

    @Query(value = """
            select exists(select 1 from settlements where seller_id=:userId
                              and status in ('SCHEDULED','HELD','RECOVERY_REQUIRED'))
                or exists(select 1 from support_tickets t left join orders o on t.order_id=o.id
                          where t.status='OPEN' and (t.user_id=:userId or o.seller_id=:userId))
                or exists(select 1 from orders
             where (buyer_id = :userId or seller_id = :userId)
               and status in ('PAYMENT_PENDING', 'PAID', 'SHIPPED', 'DELIVERED', 'REFUND_REQUESTED'))
            """, nativeQuery = true)
    boolean hasActiveTransactions(@Param("userId") UUID userId);
}
