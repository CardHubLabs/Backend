package com.kant.cardhub.mobile;

import com.kant.cardhub.auth.application.TokenHash;
import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.common.security.SensitiveDataCipher;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/users/me")
@RequiredArgsConstructor
public class DeviceController {
    private final JdbcTemplate db;
    private final SensitiveDataCipher cipher;

    public record Device(@NotBlank @Size(min=20,max=4096) String token) {}
    public record Settings(@NotNull Boolean trades,@NotNull Boolean support,@NotNull Boolean prices,@NotNull Boolean listings) {}

    @Transactional
    @PutMapping("/devices/{id}")
    public ApiResponse<Void> register(@CurrentUserId UUID user,@PathVariable UUID id,@RequestBody @Valid Device input,
                                      JwtAuthenticationToken auth) {
        String sid=auth.getToken().getClaimAsString("sid");
        if(sid==null) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        UUID family=UUID.fromString(sid);
        String platform=db.queryForList("""
            select platform from auth_sessions where user_id=? and family_id=? and platform in ('IOS','ANDROID')
            and expires_at>now() and revoked_at is null for update
            """,String.class,user,family).stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.FORBIDDEN));
        String hash=TokenHash.sha256(input.token());
        var token=cipher.encrypt(input.token());
        db.queryForList("select pg_advisory_xact_lock(hashtextextended(?,1))",hash);
        // Never inherit queued notifications when a phone changes users.
        db.update("""
            delete from push_devices where (token_hash=? or (user_id=? and family_id=?))
                and (id<>? or user_id<>? or family_id<>?)
            """,hash,user,family,id,user,family);
        if(db.update("""
            insert into push_devices(id,user_id,family_id,platform,token_hash,ciphertext,key_version)
            values(?,?,?,?,?,?,?) on conflict(id) do update set token_hash=excluded.token_hash,
            ciphertext=excluded.ciphertext,key_version=excluded.key_version,updated_at=now()
            where push_devices.user_id=excluded.user_id and push_devices.family_id=excluded.family_id
            """,id,user,family,platform,hash,token.ciphertext(),token.keyVersion())!=1)
            throw new BusinessException(ErrorCode.CONFLICT);
        return ApiResponse.empty();
    }

    @DeleteMapping("/devices/{id}")
    public ApiResponse<Void> remove(@CurrentUserId UUID user,@PathVariable UUID id) {
        db.update("delete from push_devices where id=? and user_id=?",id,user);
        return ApiResponse.empty();
    }

    @GetMapping("/notification-settings")
    public ApiResponse<Settings> preferences(@CurrentUserId UUID user) {
        return ApiResponse.success(db.query("select trades,support,prices,listings from push_preferences where user_id=?",
                (rs,n)->new Settings(rs.getBoolean(1),rs.getBoolean(2),rs.getBoolean(3),rs.getBoolean(4)),user)
                .stream().findFirst().orElse(new Settings(true,true,false,false)));
    }

    @PutMapping("/notification-settings")
    public ApiResponse<Settings> preferences(@CurrentUserId UUID user,@RequestBody @Valid Settings input) {
        db.update("""
            insert into push_preferences (user_id,trades,support,prices,listings) values(?,?,?,?,?)
            on conflict(user_id) do update set trades=excluded.trades,support=excluded.support,
               prices=excluded.prices,listings=excluded.listings,updated_at=now()
            """,user,input.trades(),input.support(),input.prices(),input.listings());
        return ApiResponse.success(input);
    }
}
