package com.kant.cardhub.user.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("(local | test | postgres-test) & !prod & !review")
public class LocalIdentityProvider implements IdentityProvider {
    @Override public String name() { return "LOCAL_TEST"; }

    @Override public Challenge begin(UUID userId, UUID requestId) {
        String code = UUID.randomUUID().toString();
        return new Challenge(hash(userId,requestId,code),null,code);
    }

    @Override public boolean verify(UUID userId, UUID requestId, String referenceHash, String proof) {
        return MessageDigest.isEqual(referenceHash.getBytes(StandardCharsets.UTF_8),
                hash(userId,requestId,proof).getBytes(StandardCharsets.UTF_8));
    }

    private static String hash(UUID userId,UUID requestId,String code) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((userId+":"+requestId+":"+code).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
