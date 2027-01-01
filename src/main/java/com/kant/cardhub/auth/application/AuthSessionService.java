package com.kant.cardhub.auth.application;

import com.kant.cardhub.auth.config.AuthProperties;
import com.kant.cardhub.auth.domain.AuthSession;
import com.kant.cardhub.auth.infrastructure.AuthSessionRepository;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.user.domain.User;
import com.kant.cardhub.user.domain.UserStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

@Service
public class AuthSessionService {

    private final AuthSessionRepository sessionRepository;
    private final JwtTokenService jwtTokenService;
    private final AuthProperties properties;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();

    public AuthSessionService(
            AuthSessionRepository sessionRepository,
            JwtTokenService jwtTokenService,
            AuthProperties properties,
            Clock clock
    ) {
        this.sessionRepository = sessionRepository;
        this.jwtTokenService = jwtTokenService;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional
    public AuthTokens create(User user, String userAgent, String remoteAddress) {
        ensureLoginAllowed(user);
        return createSession(user, userAgent, remoteAddress,"WEB",null);
    }

    @Transactional
    public AuthTokens createMobile(User user,String agent,String address,String platform) {
        ensureLoginAllowed(user);
        return createSession(user,agent,address,platform,null);
    }

    @Transactional(noRollbackFor = BusinessException.class)
    public AuthTokens reissue(String rawRefreshToken, String userAgent, String remoteAddress) {
        return rotate(rawRefreshToken,userAgent,remoteAddress,false);
    }

    @Transactional(noRollbackFor = BusinessException.class)
    public AuthTokens refreshMobile(String token,String agent,String address) {
        return rotate(token,agent,address,true);
    }

    private AuthTokens rotate(String rawRefreshToken, String userAgent,String remoteAddress,boolean mobile) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REFRESH_TOKEN);
        }
        Instant now = clock.instant();
        AuthSession current = sessionRepository.findByRefreshTokenHashForUpdate(TokenHash.sha256(rawRefreshToken))
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_REFRESH_TOKEN));
        if (mobile == "WEB".equals(current.getPlatform())) throw new BusinessException(ErrorCode.INVALID_REFRESH_TOKEN);
        if (current.revoked()) {
            if (!current.rotated()) throw new BusinessException(ErrorCode.INVALID_REFRESH_TOKEN);
            if (current.concurrentRotation(now, userAgent, remoteAddress == null ? null : TokenHash.sha256(remoteAddress))) {
                throw new BusinessException(ErrorCode.CONFLICT, "다른 창에서 로그인 정보를 갱신 중입니다.");
            }
            if (mobile) sessionRepository.revokeFamily(current.getUser().getId(), current.getFamilyId(), now);
            else sessionRepository.revokeAllActiveByUserId(current.getUser().getId(), now);
            throw new BusinessException(ErrorCode.REFRESH_TOKEN_REUSED);
        }
        if (current.expiredAt(now)) {
            current.revoke(now);
            throw new BusinessException(ErrorCode.INVALID_REFRESH_TOKEN, "만료된 refresh token입니다.");
        }
        ensureLoginAllowed(current.getUser());

        AuthTokens tokens = createSession(current.getUser(), userAgent, remoteAddress,current.getPlatform(),current);
        AuthSession replacement = sessionRepository.findByRefreshTokenHashForUpdate(TokenHash.sha256(tokens.refreshToken()))
                .orElseThrow(() -> new IllegalStateException("Replacement session was not saved"));
        current.rotate(replacement.getId(), now);
        return tokens;
    }

    @Transactional
    public void logout(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            return;
        }
        sessionRepository.findByRefreshTokenHashForUpdate(TokenHash.sha256(rawRefreshToken))
                .filter(s -> "WEB".equals(s.getPlatform()))
                .ifPresent(session -> session.revoke(clock.instant()));
    }

    @Transactional
    public void logoutMobile(String token) {
        sessionRepository.findByRefreshTokenHashForUpdate(TokenHash.sha256(token))
                .filter(s -> !"WEB".equals(s.getPlatform()) && !s.revoked())
                .ifPresent(s -> s.revoke(clock.instant()));
    }

    @Transactional
    public void revokeAll(UUID userId) {
        sessionRepository.revokeAllActiveByUserId(userId, clock.instant());
        sessionRepository.clearMetadata(userId);
    }

    private AuthTokens createSession(User user, String userAgent, String remoteAddress, String platform, AuthSession previous) {
        Instant now = clock.instant();
        String refreshToken = newRefreshToken();
        AuthSession session = new AuthSession(
                user,
                TokenHash.sha256(refreshToken),
                now.plus(properties.refreshTokenTtl()),
                userAgent,
                remoteAddress == null ? null : TokenHash.sha256(remoteAddress)
        );
        session.bind(previous==null?session.getId():previous.getFamilyId(),platform,
                previous==null?now:previous.getAuthenticatedAt());
        sessionRepository.save(session);
        JwtTokenService.AccessToken accessToken = jwtTokenService.issue(user,session.getFamilyId(),platform);
        return new AuthTokens(accessToken.value(), accessToken.expiresAt(), refreshToken);
    }

    private String newRefreshToken() {
        byte[] value = new byte[32];
        secureRandom.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private void ensureLoginAllowed(User user) {
        // Suspended accounts retain access only to the order and support allowlist in ActiveUserFilter.
        if (user.getStatus() == UserStatus.WITHDRAWN) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
    }
}
