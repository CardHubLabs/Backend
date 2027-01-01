package com.kant.cardhub.auth.infrastructure;

import com.kant.cardhub.auth.domain.AuthSession;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface AuthSessionRepository extends JpaRepository<AuthSession, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select session from AuthSession session join fetch session.user where session.refreshTokenHash = :hash")
    Optional<AuthSession> findByRefreshTokenHashForUpdate(@Param("hash") String hash);

    boolean existsByUser_IdAndFamilyIdAndRevokedAtIsNullAndExpiresAtAfter(UUID userId,UUID familyId,Instant now);

    @Modifying
    @Query("update AuthSession s set s.revokedAt=:now where s.user.id=:user and s.familyId=:family and s.revokedAt is null")
    int revokeFamily(@Param("user") UUID user,@Param("family") UUID family,@Param("now") Instant now);

    @Modifying
    @Query("update AuthSession s set s.ipHash=null, s.userAgent=null where s.user.id=:userId")
    int clearMetadata(@Param("userId") UUID userId);

    @Modifying
    @Query("""
            update AuthSession session
               set session.revokedAt = :now
             where session.user.id = :userId
               and session.revokedAt is null
            """)
    int revokeAllActiveByUserId(@Param("userId") UUID userId, @Param("now") Instant now);
}
