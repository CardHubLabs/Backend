package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class CheckoutPolicyTest {
    @Test
    void personalWebOnlyRequiresTheCoreApprovalsAndAnIdentityProviderInProduction() {
        var env = new org.springframework.mock.env.MockEnvironment();
        env.setActiveProfiles("prod","oauth");
        var mode = org.mockito.Mockito.mock(ReviewMode.class);
        var provider = java.util.Optional.of(org.mockito.Mockito.mock(com.kant.cardhub.user.application.IdentityProvider.class));
        assertThat(new CheckoutPolicy(true,true,true,true,false,false,false,mode,env,provider).blockers())
                .contains("AGE_POLICY_PENDING","IDENTITY_REVIEW_PENDING");
        env.setProperty("CARDHUB_AGE_POLICY_VERIFIED","true");
        env.setProperty("CARDHUB_IDENTITY_VERIFIED","true");
        assertThat(new CheckoutPolicy(true,true,true,true,false,false,false,mode,env,java.util.Optional.empty())
                .blockers()).containsExactly("IDENTITY_UNAVAILABLE");
        var personal=new CheckoutPolicy(true,true,true,true,false,false,false,mode,env,provider);
        assertThat(personal.blocked()).isFalse();
        assertThat(personal.identityRequired()).isTrue();
        assertThat(personal.consentRequired()).isTrue();
        assertThatThrownBy(personal::requireBusiness).isInstanceOf(BusinessException.class);
        env.setProperty("CARDHUB_BUSINESS_ENABLED","true");
        assertThat(new CheckoutPolicy(true,true,true,true,true,false,true,mode,env,provider).blocked()).isTrue();
        assertThat(new CheckoutPolicy(true,true,true,true,true,true,true,mode,env,provider).businessEnabled()).isTrue();
    }

    @Test
    void everyApprovalAndSeparateOpeningDecisionAreRequired() {
        for (int flags=0; flags<127; flags++) {
            var policy = new CheckoutPolicy((flags&1)>0,(flags&2)>0,(flags&4)>0,(flags&8)>0,
                    (flags&16)>0,(flags&32)>0,(flags&64)>0);
            assertThatThrownBy(policy::requireOpen).isInstanceOf(BusinessException.class);
        }
        assertThatCode(new CheckoutPolicy(true,true,true,true)::requireOpen).doesNotThrowAnyException();
        assertThat(SettlementService.fee(10010,500)).isEqualTo(501);
        assertThat(SettlementService.fee(10010,0)).isZero();
    }
}
