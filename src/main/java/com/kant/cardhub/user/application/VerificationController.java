package com.kant.cardhub.user.application;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import com.kant.cardhub.common.security.CurrentUserId;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class VerificationController {
    private final JdbcTemplate db;
    private final TradeEligibility eligibility;
    private final Optional<IdentityProvider> adapter;

    public record Consent(@NotBlank @Size(max=40) String termsVersion,
                          @NotBlank @Size(max=40) String privacyVersion,
                          @AssertTrue boolean acceptTerms,@AssertTrue boolean acceptPrivacy) {}
    public record Start(UUID id, Instant expiresAt, String redirectUrl, String testCode) {}
    public record Proof(@NotBlank @Size(max=2048) String proof) {}
    public record Verification(String status, Instant validUntil, boolean available) {}

    private void lockActive(UUID user) {
        if (db.queryForList("""
            select id from users where id=? and status='ACTIVE' and birth_date is not null
              and not exists(select from withdrawal_requests where user_id=users.id) for update
            """,user).isEmpty()) throw new BusinessException(ErrorCode.CONFLICT);
    }

    @GetMapping("/users/me/eligibility")
    public ApiResponse<TradeEligibility.Status> eligibility(@CurrentUserId UUID user,
                                                            @RequestParam(defaultValue="false") boolean selling) {
        return ApiResponse.success(eligibility.status(user,selling));
    }

    @PostMapping("/users/me/consents")
    @Transactional
    public ApiResponse<TradeEligibility.Status> accept(@CurrentUserId UUID user,@Valid @RequestBody Consent input) {
        lockActive(user);
        var current = eligibility.status(user,false);
        if (!current.termsVersion().equals(input.termsVersion()) || !current.privacyVersion().equals(input.privacyVersion())
                || !input.acceptPrivacy() || !input.acceptTerms()) throw new BusinessException(ErrorCode.CONFLICT);
        db.update("insert into terms_acceptances values(?,?,now()) on conflict do nothing",user,input.termsVersion());
        db.update("insert into privacy_acceptances values(?,?,now()) on conflict do nothing",user,input.privacyVersion());
        db.update("update users set terms_agreed_at=coalesce(terms_agreed_at,now()) where id=?",user);
        return eligibility(user,false);
    }

    @GetMapping("/users/me/consents")
    public ApiResponse<?> accepted(@CurrentUserId UUID user) {
        return ApiResponse.success(db.queryForList("""
            select 'TERMS' as document,terms_version as version,accepted_at from terms_acceptances where user_id=?
            union all select 'PRIVACY',privacy_version,accepted_at from privacy_acceptances where user_id=?
            order by accepted_at desc,document
            """,user,user));
    }

    @PostMapping("/identity-verifications")
    @Transactional
    public ApiResponse<Start> start(@CurrentUserId UUID user) {
        var provider = adapter.orElseThrow(()->new BusinessException(ErrorCode.CONFLICT,"본인확인 준비 중입니다."));
        lockActive(user);
        if (db.queryForObject("""
            select count(*) from identity_verifications where user_id=? and created_at>now()-interval '10 minutes'
            """,Integer.class,user)>=5) throw new BusinessException(ErrorCode.CONFLICT);
        db.update("""
            update identity_verifications set status='EXPIRED',challenge_hash=null
            where user_id=? and status='PENDING'
            """,user);
        UUID id = UUID.randomUUID();
        var challenge = provider.begin(user,id);
        Instant expires = db.queryForObject("""
            insert into identity_verifications(id,user_id,provider,challenge_hash,status,expires_at)
            values(?,?,?,?,'PENDING',now()+interval '10 minutes') returning expires_at
            """,java.sql.Timestamp.class,id,user,provider.name(),challenge.referenceHash()).toInstant();
        return ApiResponse.success(new Start(id,expires,challenge.redirectUrl(),challenge.testCode()));
    }

    @PostMapping("/identity-verifications/{id}/complete")
    @Transactional
    public ApiResponse<Verification> complete(@CurrentUserId UUID user, @PathVariable UUID id,
                                               @RequestBody @Valid Proof proof) {
        var provider = adapter.orElseThrow(()->new BusinessException(ErrorCode.CONFLICT));
        lockActive(user);
        String hash = db.queryForList("""
            select challenge_hash from identity_verifications where id=? and user_id=? and provider=?
              and status='PENDING' and expires_at>now() for update
            """,String.class,id,user,provider.name()).stream().findFirst()
                .orElseThrow(()->new BusinessException(ErrorCode.CONFLICT));
        boolean verified = provider.verify(user,id,hash,proof.proof());
        if (verified) db.update("""
            update identity_verifications set status='REVOKED' where user_id=? and status='VERIFIED'
            """,user);
        return ApiResponse.success(db.queryForObject("""
            update identity_verifications set status=?,challenge_hash=null,verified_at=case when ? then now() end,
              valid_until=case when ? then now()+interval '1 year' end where id=? returning status,valid_until
            """,(rs,n)->new Verification(rs.getString(1),verified ? rs.getTimestamp(2).toInstant() : null,true),
                verified?"VERIFIED":"FAILED",verified,verified,id));
    }

    @GetMapping("/users/me/verification")
    public ApiResponse<Verification> verification(@CurrentUserId UUID user) {
        return ApiResponse.success(db.query("""
            select case when (status='PENDING' and expires_at<=now()) or (status='VERIFIED' and valid_until<=now())
                   then 'EXPIRED' else status end,valid_until
            from identity_verifications where user_id=? and provider=?
            order by (status='VERIFIED' and valid_until>now()) desc,created_at desc,id limit 1
            """,(rs,n)->new Verification(rs.getString(1),rs.getTimestamp(2)==null?null:rs.getTimestamp(2).toInstant(),true),
            user,adapter.map(IdentityProvider::name).orElse(null)).stream().findFirst()
            .orElse(new Verification("NONE",null,adapter.isPresent())));
    }
}
