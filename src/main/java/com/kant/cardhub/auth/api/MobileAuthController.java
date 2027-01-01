package com.kant.cardhub.auth.api;

import com.kant.cardhub.auth.application.*;
import com.kant.cardhub.auth.infrastructure.AuthSessionRepository;
import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.security.CurrentUserId;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class MobileAuthController {
    private final MobileGrants grants;
    private final com.kant.cardhub.mobile.AppReleasePolicy releases;
    private final AuthSessionService sessions;
    private final AuthSessionRepository repository;
    private final JdbcTemplate db;

    public record Login(@NotNull @Pattern(regexp="google|kakao|naver|apple") String provider,
                        @NotNull @Pattern(regexp="IOS|ANDROID") String platform,
                        @NotNull @Pattern(regexp="[a-zA-Z0-9_-]{43}") String codeChallenge,
                        @NotNull @Pattern(regexp="[a-zA-Z0-9_-]{22,128}") String state) {}
    public record Code(@NotNull @Pattern(regexp="[a-zA-Z0-9_-]{43}") String code,
                       @NotNull @Pattern(regexp="[a-zA-Z0-9._~-]{43,128}") String codeVerifier,
                       @NotNull @Pattern(regexp="[a-zA-Z0-9_-]{22,128}") String state) {}
    public record Refresh(@NotBlank @Size(max=128) String refreshToken) {}
    public record Session(UUID id,String platform,Instant signedInAt,Instant expiresAt,boolean current) {}

    @PostMapping("/auth/mobile/start")
    public ApiResponse<MobileGrants.Start> start(@RequestHeader(name="X-App-Build",required=false) String build,
                                                @RequestBody @Valid Login input) {
        releases.requireEnabled(input.platform(),build);
        return ApiResponse.success(grants.start(input.provider(),input.platform(),input.codeChallenge(),input.state(),null));
    }

    @PostMapping("/users/me/social-links")
    public ApiResponse<MobileGrants.Start> link(@CurrentUserId UUID user,JwtAuthenticationToken jwt,
                                                @RequestHeader(name="X-App-Build",required=false) String build,
                                                @RequestBody @Valid Login input) {
        releases.requireEnabled(input.platform(),build);
        grants.requireRecent(jwt,user);
        return ApiResponse.success(grants.start(input.provider(),input.platform(),input.codeChallenge(),input.state(),user));
    }

    @PostMapping("/auth/mobile/exchange")
    public ApiResponse<MobileGrants.Exchange> exchange(@RequestBody @Valid Code code,JwtAuthenticationToken jwt,
                                                       HttpServletRequest request) {
        return ApiResponse.success(grants.exchange(code.code(),code.codeVerifier(),code.state(),jwt,request));
    }

    @PostMapping("/auth/mobile/refresh")
    public ApiResponse<AuthTokens> refresh(@RequestBody @Valid Refresh input,HttpServletRequest request) {
        return ApiResponse.success(sessions.refreshMobile(input.refreshToken(),request.getHeader("User-Agent"),request.getRemoteAddr()));
    }

    @PostMapping("/auth/mobile/logout")
    public ApiResponse<Void> logout(@RequestBody @Valid Refresh input) {
        sessions.logoutMobile(input.refreshToken());
        return ApiResponse.empty();
    }

    @GetMapping("/users/me/sessions")
    public ApiResponse<List<Session>> list(@CurrentUserId UUID user, JwtAuthenticationToken jwt) {
        return ApiResponse.success(db.query("""
            select family_id,platform,authenticated_at,expires_at from auth_sessions
            where user_id=? and revoked_at is null and expires_at>now() order by authenticated_at desc
            """,(rs,n)->new Session(rs.getObject(1,UUID.class),rs.getString(2),rs.getTimestamp(3).toInstant(),
                rs.getTimestamp(4).toInstant(),rs.getString(1).equals(jwt.getToken().getClaimAsString("sid"))),user));
    }

    @Transactional
    @DeleteMapping("/users/me/sessions/{id}")
    public ApiResponse<Void> logoutOne(@CurrentUserId UUID user,@PathVariable UUID id) {
        repository.revokeFamily(user,id,Instant.now());
        return ApiResponse.empty();
    }

    @PostMapping("/auth/logout-all")
    public ApiResponse<Void> logoutAll(@CurrentUserId UUID user) {
        sessions.revokeAll(user);
        return ApiResponse.empty();
    }
}
