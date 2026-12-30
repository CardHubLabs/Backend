package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** This switch only stops new purchases. Recovery, refunds and existing orders must remain available. */
@Component
public class CheckoutPolicy {
    private final boolean open;

    public CheckoutPolicy(boolean checkout,boolean pg,boolean manual,boolean offers) {
        this(checkout,pg,manual,offers,true,true,true);
    }

    public CheckoutPolicy(boolean checkout,boolean pg,boolean manual,boolean offers,
                          boolean business,boolean partial,boolean calendar) {
        this.open = checkout && pg && manual && offers && business && partial && calendar;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CheckoutPolicy(
            @Value("${cardhub.release.checkout:true}") boolean checkout,
            @Value("${cardhub.release.pg-approved:true}") boolean pgApproved,
            @Value("${cardhub.release.manual-settlement-approved:true}") boolean manualApproved,
            @Value("${cardhub.release.offers-verified:true}") boolean offersVerified,
            @Value("${cardhub.release.business-verified:true}") boolean business,
            @Value("${cardhub.release.partial-refund-verified:true}") boolean partial,
            @Value("${cardhub.release.calendar-verified:true}") boolean calendar, ReviewMode mode) {
        this.open = mode.active() ? mode.sandboxCheckout()
                : checkout && pgApproved && manualApproved && offersVerified && business && partial && calendar;
    }

    public boolean blocked() { return !open; }

    public void requireOpen() {
        if (!open) throw new BusinessException(ErrorCode.CHECKOUT_DISABLED);
    }
}
