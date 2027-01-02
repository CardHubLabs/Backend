package com.kant.cardhub.user.application;

import java.util.UUID;

/** A live adapter must check the provider's result, the stored request and the user's profile on the server. */
public interface IdentityProvider {
    record Challenge(String referenceHash, String redirectUrl, String testCode) {}
    String name();
    Challenge begin(UUID userId, UUID requestId);
    boolean verify(UUID userId, UUID requestId, String referenceHash, String proof);
}
