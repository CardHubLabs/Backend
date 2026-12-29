package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** This switch only stops new purchases. Recovery, refunds and existing orders must remain available. */
@Component
public class CheckoutPolicy {
    private final boolean open;

    public CheckoutPolicy(
            @Value("${cardhub.release.checkout:true}") boolean checkout,
            @Value("${cardhub.release.pg-approved:true}") boolean pgApproved,
            @Value("${cardhub.release.manual-settlement-approved:true}") boolean manualApproved,
            @Value("${cardhub.release.offers-verified:true}") boolean offersVerified) {
        this.open = checkout && pgApproved && manualApproved && offersVerified;
    }

    public boolean blocked() { return !open; }

    public void requireOpen() {
        if (!open) throw new BusinessException(ErrorCode.CHECKOUT_DISABLED);
    }
}
