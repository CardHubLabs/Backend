package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class CheckoutPolicyTest {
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
