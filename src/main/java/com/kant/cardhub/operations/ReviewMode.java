package com.kant.cardhub.operations;

import com.kant.cardhub.payment.infrastructure.TossPaymentProperties;
import java.util.Arrays;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** The isolated test storefront has no authority to attest to any launch condition. */
@Component
public final class ReviewMode {
    private final boolean review;
    private final boolean sandboxCheckout;
    private final boolean allowTransfers;

    public ReviewMode(Environment env, TossPaymentProperties payment) {
        var profiles = Arrays.asList(env.getActiveProfiles());
        review = profiles.contains("review");
        sandboxCheckout = env.getProperty("CARDHUB_REVIEW_CHECKOUT_ENABLED", Boolean.class, false);
        if (sandboxCheckout && !review)
            throw new IllegalStateException("Test checkout requires the review profile");
        if (review) {
            if (!profiles.contains("oauth") || !Set.of("review", "oauth").containsAll(profiles)
                    || !"toss".equals(payment.provider()) || !"https://api.tosspayments.com".equals(payment.baseUrl())
                    || payment.secretKey() == null || !payment.secretKey().matches("test_sk_[A-Za-z0-9_-]+")
                    || !"kms".equals(env.getProperty("cardhub.security.cipher-provider"))
                    || !"s3".equals(env.getProperty("cardhub.storage.provider"))
                    || !env.getProperty("cardhub.auth.refresh-cookie-secure", Boolean.class, false)
                    || !env.getProperty("spring.datasource.url","").matches("jdbc:postgresql://[^/?]+/foil_review(\\?.*)?")
                    || !env.getProperty("TOSS_SECURITY_KEY","").matches("[0-9a-fA-F]{64}"))
                throw new IllegalStateException("Review requires isolated storage, review DB and Toss test credentials");
            for (String flag : Set.of("checkout","pg-approved","manual-settlement-approved","offers-verified",
                    "business-verified","partial-refund-verified","calendar-verified")) {
                if (env.getProperty("cardhub.release."+flag, Boolean.class, false))
                    throw new IllegalStateException("Production approvals are forbidden in review");
            }
        }
        allowTransfers = !review && (!profiles.contains("prod") ||
                (env.getProperty("cardhub.release.manual-settlement-approved", Boolean.class, false)
                && env.getProperty("cardhub.release.pg-approved", Boolean.class, false)));
    }

    public boolean active() { return review; }
    public boolean sandboxCheckout() { return sandboxCheckout; }
    public boolean allowTransfers() { return allowTransfers; }
}
