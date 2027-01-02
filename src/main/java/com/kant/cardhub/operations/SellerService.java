package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.common.security.SensitiveDataCipher;
import com.kant.cardhub.common.security.SensitiveDataCipher.EncryptedValue;
import com.kant.cardhub.user.application.ActiveUserLock;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class SellerService {
    private final JdbcTemplate db;
    private final SensitiveDataCipher cipher;
    private final ActiveUserLock users;
    private final com.kant.cardhub.user.application.TradeEligibility eligibility;
    private final MarketAudit audit;
    private final com.kant.cardhub.notification.application.NotificationService notifications;

    public record Application(@NotBlank @Pattern(regexp="INDIVIDUAL") String sellerType,
                              @NotBlank @Pattern(regexp="010[0-9]{8}") String phone,
                              @NotBlank @Email @Size(max=254) String email) {}
    public record Account(@NotBlank @Size(max=40) String bank,
                          @NotBlank @Pattern(regexp="[0-9]{8,20}") String number,
                          @NotBlank @Size(max=60) String holder) {}
    public record Review(@NotNull UUID verificationId, @NotNull UUID accountId,
                         @AssertTrue boolean contactsVerified, @AssertTrue boolean accountOwnerVerified,
                         @NotBlank @Size(max=120) String evidenceRef) {}
    public record Profile(UUID userId, UUID verificationId, UUID accountId, String bank, String lastFour,
                          boolean verified, boolean ready, String status, String rejectionReason) {}
    public record Reject(@NotNull UUID verificationId, @NotNull UUID accountId, @NotBlank @Size(max=500) String reason) {}
    public record Evidence(String phone, String email, String holder, String number, String bank,
                           UUID verificationId, UUID accountId) {}

    @Transactional
    public Profile apply(UUID userId, Application req) {
        users.requireActive(userId);
        requireChangeAllowed(userId);
        if(Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from seller_profiles where user_id=? and seller_type='SOLE_TRADER')",Boolean.class,userId))
                && !"SOLE_TRADER".equals(req.sellerType())) throw new BusinessException(ErrorCode.CONFLICT);
        var phone = cipher.encrypt(req.phone());
        var email = cipher.encrypt(req.email().trim());
        db.update("""
            insert into seller_profiles(user_id,seller_type,phone_ciphertext,email_ciphertext,key_version,
                verification_id,requested_at)
            values(?, ?, ?, ?, ?, ?, current_timestamp)
            on conflict(user_id) do update set seller_type=excluded.seller_type,phone_ciphertext=excluded.phone_ciphertext,
                email_ciphertext=excluded.email_ciphertext,key_version=excluded.key_version,
                verification_id=excluded.verification_id,requested_at=current_timestamp,
                verified_at=null,verified_by=null,evidence_ref=null,rejected_at=null,rejection_reason=null
            """,userId,req.sellerType(),phone.ciphertext(),email.ciphertext(),phone.keyVersion(),UUID.randomUUID());
        return profile(userId);
    }

    @Transactional
    public Profile account(UUID userId, Account req) {
        users.requireActive(userId);
        requireChangeAllowed(userId);
        if (profile(userId).verificationId()==null) throw new BusinessException(ErrorCode.VALIDATION_ERROR,"판매자 정보를 먼저 등록해 주세요.");
        var number = cipher.encrypt(req.number());
        var holder = cipher.encrypt(req.holder().trim());
        db.update("""
            update seller_profiles set rejected_at=null,rejection_reason=null,verified_at=null,verified_by=null,
                   requested_at=current_timestamp,evidence_ref=null where user_id=?
            """,userId);
        db.update("update payout_accounts set retired_at=current_timestamp where seller_id=? and retired_at is null",userId);
        db.update("""
            insert into payout_accounts(id,seller_id,bank,account_ciphertext,holder_ciphertext,key_version,last_four,created_at)
            values(?,?,?,?,?,?,?,current_timestamp)
            """,UUID.randomUUID(),userId,req.bank().trim(),number.ciphertext(),holder.ciphertext(),number.keyVersion(),
                req.number().substring(req.number().length()-4));
        return profile(userId);
    }

    private void requireChangeAllowed(UUID userId) {
        if (Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from listings where seller_id=? and status in ('ACTIVE','RESERVED'))
                or exists(select 1 from settlements where seller_id=? and (claimed_by is not null or status in ('SCHEDULED','RECOVERY_REQUIRED')))
                or exists(select 1 from item_refunds x join orders o on o.id=x.order_id
                    where o.seller_id=? and x.recovery_due>0 and x.recovered_at is null)
                or exists(select 1 from orders where seller_id=? and status in
                    ('PAYMENT_PENDING','PAID','SHIPPED','DELIVERED','REFUND_REQUESTED'))
            """,Boolean.class,userId,userId,userId,userId))) {
            throw new BusinessException(ErrorCode.CONFLICT,"판매 중인 매물을 숨기고 진행 중인 거래를 마친 후 변경해 주세요.");
        }
    }

    public Profile profile(UUID userId) {
        return db.query("""
            select p.user_id,p.verification_id,a.id,a.bank,a.last_four,p.verified_at is not null,
                   p.verified_at is not null and a.verified_at is not null and u.status='ACTIVE',
                   case when p.rejected_at is not null then 'REJECTED' when a.id is null then 'ACCOUNT_REQUIRED'
                        when p.verified_at is not null and a.verified_at is not null then 'APPROVED' else 'PENDING' end,
                   p.rejection_reason
            from seller_profiles p join users u on u.id=p.user_id
            left join payout_accounts a on a.seller_id=p.user_id and a.retired_at is null where p.user_id=?
            """,(rs,n) -> new Profile(userId,rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),
                rs.getString(5),rs.getBoolean(6),rs.getBoolean(7),rs.getString(8),rs.getString(9)),userId).stream().findFirst()
                .orElse(new Profile(userId,null,null,null,null,false,false,"NOT_APPLIED",null));
    }

    public void requireReady(UUID sellerId) {
        eligibility.require(sellerId,true);
        if (!profile(sellerId).ready()) throw new BusinessException(ErrorCode.SELLER_NOT_READY,
                "개인 판매자 인증과 정산 계좌 확인을 완료해 주세요.");
    }

    public List<Map<String,Object>> pending(int page) {
        return db.queryForList("""
            select p.user_id,p.verification_id,a.id as account_id,a.bank,a.last_four,p.requested_at,p.seller_type
            from seller_profiles p join payout_accounts a on a.seller_id=p.user_id and a.retired_at is null
            join users u on u.id=p.user_id and u.status='ACTIVE'
            where p.rejected_at is null and (p.verified_at is null or a.verified_at is null)
            order by p.requested_at,p.user_id limit 50 offset ?
            """, MarketAudit.offset(page));
    }

    // Send full contact and banking data only to an authenticated reviewer, never to the public listing API.
    @Transactional
    public Evidence inspect(UUID actor, UUID seller, String reason) {
        if (actor.equals(seller)) throw new BusinessException(ErrorCode.FORBIDDEN);
        audit.record(actor,"SELLER_PRIVATE_VIEW",seller,reason);
        return db.query("""
            select p.*,a.id as account_id,a.bank,a.holder_ciphertext,a.account_ciphertext,a.key_version as account_key
            from seller_profiles p join payout_accounts a on a.seller_id=p.user_id and a.retired_at is null
            where p.user_id=?
            """,(r,n) -> new Evidence(
                cipher.decrypt(new EncryptedValue(r.getString("phone_ciphertext"),r.getString("key_version"))),
                cipher.decrypt(new EncryptedValue(r.getString("email_ciphertext"),r.getString("key_version"))),
                cipher.decrypt(new EncryptedValue(r.getString("holder_ciphertext"),r.getString("account_key"))),
                cipher.decrypt(new EncryptedValue(r.getString("account_ciphertext"),r.getString("account_key"))),
                r.getString("bank"), r.getObject("verification_id",UUID.class),r.getObject("account_id",UUID.class)),
                seller).stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    @Transactional
    public Profile verify(UUID actor, UUID seller, Review req) {
        if (actor.equals(seller)) throw new BusinessException(ErrorCode.FORBIDDEN);
        users.requireActive(seller);
        if (!req.contactsVerified() || !req.accountOwnerVerified())
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        MarketAudit.changed(db.update("""
            update seller_profiles set verified_at=current_timestamp,verified_by=?,evidence_ref=?
            where user_id=? and verification_id=? and verified_at is null and rejected_at is null
            and (seller_type='INDIVIDUAL' or exists(select 1 from business_applications b
                where b.verification_id=seller_profiles.verification_id and b.seller_id=user_id and b.checked_by=? and b.checked_account=?))
            """,actor,req.evidenceRef(),seller,req.verificationId(),actor,req.accountId()));
        MarketAudit.changed(db.update("""
            update payout_accounts set verified_at=current_timestamp,verified_by=?
            where seller_id=? and id=? and retired_at is null
            """,actor,seller,req.accountId()));
        decision(actor,seller,req.verificationId(),req.accountId(),"APPROVED",null);
        audit.record(actor,"SELLER_VERIFY",seller,req.evidenceRef());
        return profile(seller);
    }
    @Transactional
    public Profile reject(UUID actor, UUID seller, Reject req) {
        if (actor.equals(seller)) throw new BusinessException(ErrorCode.FORBIDDEN);
        users.requireActive(seller);
        MarketAudit.changed(db.update("""
            update seller_profiles set rejected_at=now(),rejection_reason=?
            where user_id=? and verification_id=? and verified_at is null and rejected_at is null
              and exists(select 1 from payout_accounts where id=? and seller_id=? and retired_at is null)
            """,req.reason(),seller,req.verificationId(),req.accountId(),seller));
        decision(actor,seller,req.verificationId(),req.accountId(),"REJECTED",req.reason());
        audit.record(actor,"SELLER_REJECT",seller,req.reason());
        return profile(seller);
    }

    private void decision(UUID actor, UUID seller, UUID verification, UUID account, String status, String reason) {
        db.update("""
            insert into seller_decisions(id,seller_id,verification_id,account_id,actor_id,decision,reason)
            values(?,?,?,?,?,?,?)
            """,UUID.randomUUID(),seller,verification,account,actor,status,reason);
        notifications.send(new com.kant.cardhub.notification.application.NotificationCommand(seller,
                com.kant.cardhub.notification.domain.NotificationType.SELLER_REVIEW,
                "판매자 심사 결과가 도착했습니다.", "판매자 정보에서 결과를 확인해 주세요.",
                "SELLER", seller, "seller-review:"+verification+":"+account));
    }

    public List<Map<String,Object>> history(UUID seller, int page) {
        return db.queryForList("select * from seller_decisions where seller_id=? order by created_at desc,id limit 50 offset ?",
                seller,MarketAudit.offset(page));
    }
}
