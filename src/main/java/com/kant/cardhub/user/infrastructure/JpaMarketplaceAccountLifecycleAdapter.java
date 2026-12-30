package com.kant.cardhub.user.infrastructure;

import com.kant.cardhub.user.application.port.MarketplaceAccountLifecyclePort;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.UUID;

@Repository
public class JpaMarketplaceAccountLifecycleAdapter implements MarketplaceAccountLifecyclePort {

    @PersistenceContext
    private EntityManager entityManager;

    @Override
    public void suspend(UUID userId, Instant now) {
        hideActiveListings(userId, now);
        expireOpenOffers(userId, now);
    }

    @Override
    public void withdraw(UUID userId, Instant now) {
        entityManager.createNativeQuery("""
                        update listings
                           set status = 'DELETED', updated_at = :now, version = version + 1
                         where seller_id = :userId and status in ('ACTIVE', 'HIDDEN')
                        """)
                .setParameter("userId", userId)
                .setParameter("now", now)
                .executeUpdate();
        expireOpenOffers(userId, now);
        entityManager.createNativeQuery("delete from shop_follows where user_id=:userId or seller_id=:userId")
                .setParameter("userId",userId).executeUpdate();
        entityManager.createNativeQuery("delete from favorite_languages where user_id=:userId")
                .setParameter("userId",userId).executeUpdate();
        entityManager.createNativeQuery("update purchase_bids set cancelled_at=:now where buyer_id=:userId and cancelled_at is null")
                .setParameter("userId",userId).setParameter("now",now).executeUpdate();
        entityManager.createNativeQuery("delete from business_applications b where seller_id=:userId and not exists(select 1 from business_orders o where o.verification_id=b.verification_id)")
                .setParameter("userId",userId).executeUpdate();
        entityManager.createNativeQuery("delete from saved_addresses where user_id=:userId")
                .setParameter("userId", userId).executeUpdate();
        // Keep the foreign keys for completed settlements, remove contact and bank details.
        entityManager.createNativeQuery("""
                        update payout_accounts set retired_at=coalesce(retired_at,:now), account_ciphertext='',
                             holder_ciphertext='', bank='-', last_four='----' where seller_id=:userId
                        """).setParameter("now", now).setParameter("userId", userId).executeUpdate();
        entityManager.createNativeQuery("""
                        update seller_profiles set phone_ciphertext='', email_ciphertext='', verified_at=null,
                             evidence_ref=null, intro=null, pause_reason=null, rejection_reason=null where user_id=:userId
                        """).setParameter("userId", userId).executeUpdate();
        entityManager.createNativeQuery("delete from cart_items where user_id = :userId")
                .setParameter("userId", userId)
                .executeUpdate();
        entityManager.createNativeQuery("delete from favorites where user_id = :userId")
                .setParameter("userId", userId)
                .executeUpdate();
        entityManager.createNativeQuery("""
                        update price_alerts
                           set active = false, updated_at = :now, version = version + 1
                         where user_id = :userId and active = true
                        """)
                .setParameter("userId", userId)
                .setParameter("now", now)
                .executeUpdate();
    }

    private void hideActiveListings(UUID userId, Instant now) {
        entityManager.createNativeQuery("""
                        update listings
                           set status = 'HIDDEN', updated_at = :now, version = version + 1
                         where seller_id = :userId and status = 'ACTIVE'
                        """)
                .setParameter("userId", userId)
                .setParameter("now", now)
                .executeUpdate();
    }

    private void expireOpenOffers(UUID userId, Instant now) {
        entityManager.createNativeQuery("""
                        with expired as (
                        update offers
                           set status = 'EXPIRED', updated_at = :now, version = version + 1
                         where (seller_id = :userId or buyer_id = :userId)
                           and status in ('PENDING', 'COUNTERED', 'ACCEPTED')
                           returning id,seller_id,buyer_id
                        ), history as (
                           insert into offer_actions(id,offer_id,action_type,created_at)
                           select gen_random_uuid(),id,'EXPIRED',:now from expired
                        )
                        insert into notifications(id,user_id,type,title,message,reference_type,reference_id,dedupe_key)
                        select gen_random_uuid(),case when seller_id=:userId then buyer_id else seller_id end,
                            'OFFER_EXPIRED','가격 제안이 종료되었습니다.','상대방이 현재 거래할 수 없습니다.',
                            'OFFER',id,concat('account-offer:',id) from expired on conflict do nothing
                        """)
                .setParameter("userId", userId)
                .setParameter("now", now)
                .executeUpdate();
    }
}
