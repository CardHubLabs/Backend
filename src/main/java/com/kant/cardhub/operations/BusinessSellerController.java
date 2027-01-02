package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.common.security.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class BusinessSellerController {
    private final CheckoutPolicy checkout;
    private final SellerService sellers;
    private final SensitiveDataCipher cipher;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final MarketAudit audit;

    public record Disclosure(@NotBlank @Size(max=100) String name,@NotBlank @Size(max=60) String owner,
            @NotBlank @Pattern(regexp="[0-9]{10}") String registrationNo,
            @NotBlank @Size(max=100) String mailOrderRegistration,
            @NotBlank @Size(max=300) String address,@NotBlank @Pattern(regexp="[0-9]{8,12}") String supportPhone,
            @NotBlank @Email @Size(max=254) String supportEmail,
            @NotBlank @Size(max=300) String returnAddress) {}
    public record Application(@NotNull @Valid Disclosure business,
            @NotBlank @Pattern(regexp="010[0-9]{8}") String contactPhone,
            @NotBlank @Email @Size(max=254) String contactEmail,
            @NotBlank @Size(max=120) String registrationProofRef,
            @NotBlank @Size(max=120) String ownerProofRef) {}
    public record Inspection(UUID verificationId,Disclosure business,List<String> proofRefs) {}
    public record Decision(@NotNull @Valid SellerService.Review review,
            @AssertTrue boolean registrationChecked,@AssertTrue boolean ownerChecked,@AssertTrue boolean domesticSoleTrader) {}
    public record Snapshot(Disclosure business,String policyVersion,int withdrawalDays,Instant withdrawUntil) {}

    @PostMapping("/sellers/business-applications")
    @Transactional
    public ApiResponse<SellerService.Profile> submit(@CurrentUserId UUID user,@RequestBody @Valid Application request) {
        checkout.requireBusiness();
        var profile=sellers.apply(user,new SellerService.Application("SOLE_TRADER",request.contactPhone(),request.contactEmail()));
        var info=cipher.encrypt(mapper.writeValueAsString(request.business()));
        var proof=cipher.encrypt(mapper.writeValueAsString(List.of(request.registrationProofRef(),request.ownerProofRef())));
        db.update("""
            insert into business_applications(verification_id,seller_id,business_ciphertext,key_version,proof_ciphertext,proof_key_version)
            values (?,?,?,?,?,?)
            """,profile.verificationId(),user,info.ciphertext(),info.keyVersion(),proof.ciphertext(),proof.keyVersion());
        return ApiResponse.success(profile);
    }

    @PostMapping("/admin/sellers/{id}/business-inspection")
    @Transactional
    public ApiResponse<Inspection> inspect(@CurrentUserId UUID actor,@PathVariable UUID id,
                                          @Valid @RequestBody OperationsController.Reason reason) {
        if(actor.equals(id)) throw new BusinessException(ErrorCode.FORBIDDEN);
        var rows=db.query("""
            select b.* from business_applications b join seller_profiles p using(verification_id) where p.user_id=?
            """,(r,n)->new Inspection(r.getObject("verification_id",UUID.class),
            disclosure(r.getString("business_ciphertext"),r.getString("key_version")),
            List.of(mapper.readValue(cipher.decrypt(new SensitiveDataCipher.EncryptedValue(
              r.getString("proof_ciphertext"),r.getString("proof_key_version"))),String[].class))),id);
        if(rows.isEmpty()) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        audit.record(actor,"BUSINESS_INSPECT",id,reason.reason());
        return ApiResponse.success(rows.getFirst());
    }

    @Transactional
    @PostMapping("/admin/sellers/{id}/business-verification")
    public ApiResponse<SellerService.Profile> approve(@CurrentUserId UUID actor,@PathVariable UUID id,
                                                      @RequestBody @Valid Decision input) {
        if(actor.equals(id)) throw new BusinessException(ErrorCode.FORBIDDEN);
        checkout.requireBusiness();
        MarketAudit.changed(db.update("""
            update business_applications set checked_by=?,checked_at=now(),checked_account=?
            where verification_id=? and seller_id=?
            """,actor,input.review().accountId(),input.review().verificationId(),id));
        return ApiResponse.success(sellers.verify(actor,id,input.review()));
    }

    @GetMapping("/sellers/{id}/business")
    public ApiResponse<Disclosure> publicInfo(@PathVariable UUID id) {
        return ApiResponse.success(db.query("""
            select b.business_ciphertext,b.key_version from business_applications b join seller_profiles p using(verification_id)
            join users u on p.user_id=u.id where u.id=? and u.status='ACTIVE' and p.verified_at is not null
             and b.checked_at is not null and b.seller_id=p.user_id
            """,(r,n)->disclosure(r.getString(1),r.getString(2)),id).stream().findFirst().orElse(null));
    }

    @GetMapping("/orders/{id}/business")
    public ApiResponse<Snapshot> snapshot(@PathVariable UUID id,@CurrentUserId UUID user) {
        return ApiResponse.success(db.query("""
            select b.business_ciphertext,b.key_version,s.policy_version,s.withdrawal_days,s.withdraw_until
            from business_orders s join business_applications b using(verification_id) join orders o on o.id=s.order_id
            where s.order_id=? and ? in (o.buyer_id,o.seller_id)
            """,(r,n)->new Snapshot(disclosure(r.getString(1),r.getString(2)),r.getString(3),r.getInt(4),
                    r.getTimestamp(5)==null?null:r.getTimestamp(5).toInstant()),id,user).stream().findFirst().orElse(null));
    }

    private Disclosure disclosure(String value,String version) {
        return mapper.readValue(cipher.decrypt(new SensitiveDataCipher.EncryptedValue(value,version)),Disclosure.class);
    }
}
