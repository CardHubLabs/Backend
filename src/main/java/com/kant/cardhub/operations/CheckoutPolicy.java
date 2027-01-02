package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** This switch only stops new purchases. Recovery, refunds and existing orders must remain available. */
@Component
public class CheckoutPolicy {
    private final boolean open;
    private final boolean businessEnabled;
    private final boolean identityRequired;
    private final boolean consentRequired;
    private final java.util.List<String> blockers;

    public CheckoutPolicy(boolean checkout,boolean pg,boolean manual,boolean offers) {
        this(checkout,pg,manual,offers,true,true,true);
    }

    public CheckoutPolicy(boolean checkout,boolean pg,boolean manual,boolean offers,
                          boolean business,boolean partial,boolean calendar) {
        this.open = checkout && pg && manual && offers && business && partial && calendar;
        this.businessEnabled = business && partial && calendar;
        this.identityRequired = false;
        this.consentRequired = false;
        this.blockers = open ? java.util.List.of() : java.util.List.of("CHECKOUT_DISABLED");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CheckoutPolicy(
            @Value("${cardhub.release.checkout:true}") boolean checkout,
            @Value("${cardhub.release.pg-approved:true}") boolean pgApproved,
            @Value("${cardhub.release.manual-settlement-approved:true}") boolean manualApproved,
            @Value("${cardhub.release.offers-verified:true}") boolean offersVerified,
            @Value("${cardhub.release.business-verified:true}") boolean business,
            @Value("${cardhub.release.partial-refund-verified:true}") boolean partial,
            @Value("${cardhub.release.calendar-verified:true}") boolean calendar, ReviewMode mode,
            org.springframework.core.env.Environment env,
            java.util.Optional<com.kant.cardhub.user.application.IdentityProvider> provider) {
        boolean prod = env.matchesProfiles("prod");
        boolean enableBusiness = !mode.active() && env.getProperty("CARDHUB_BUSINESS_ENABLED",Boolean.class,!prod);
        this.businessEnabled = enableBusiness && business && partial && calendar;
        this.identityRequired = prod || env.getProperty("CARDHUB_IDENTITY_REQUIRED",Boolean.class,false);
        this.consentRequired = prod || env.getProperty("CARDHUB_CONSENT_REQUIRED",Boolean.class,false);
        var reasons = new java.util.ArrayList<String>();
        if (mode.active()) {
            if (!mode.sandboxCheckout()) reasons.add("SANDBOX_DISABLED");
        } else {
            if (!checkout) reasons.add("CHECKOUT_DISABLED");
            if (!pgApproved || !manualApproved || !offersVerified) reasons.add("RELEASE_REVIEW_PENDING");
            if (enableBusiness && !businessEnabled) reasons.add("BUSINESS_REVIEW_PENDING");
            if (prod && !env.getProperty("CARDHUB_AGE_POLICY_VERIFIED",Boolean.class,false))
                reasons.add("AGE_POLICY_PENDING");
            if (prod && !env.getProperty("CARDHUB_IDENTITY_VERIFIED",Boolean.class,false))
                reasons.add("IDENTITY_REVIEW_PENDING");
        }
        if (identityRequired && provider.isEmpty()) reasons.add("IDENTITY_UNAVAILABLE");
        this.blockers = java.util.List.copyOf(reasons);
        this.open = reasons.isEmpty();
    }

    public boolean businessEnabled() { return businessEnabled; }
    public boolean identityRequired() { return identityRequired; }
    public boolean consentRequired() { return consentRequired; }
    public java.util.List<String> blockers() { return blockers; }

    public void requireBusiness() {
        if (!businessEnabled) throw new BusinessException(ErrorCode.CONFLICT,"사업자 판매를 준비 중입니다.");
    }

    public boolean blocked() { return !open; }

    public void requireOpen() {
        if (!open) throw new BusinessException(ErrorCode.CHECKOUT_DISABLED);
    }
}
