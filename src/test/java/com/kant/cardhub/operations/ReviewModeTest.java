package com.kant.cardhub.operations;

import com.kant.cardhub.payment.infrastructure.TossPaymentProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.*;

class ReviewModeTest {
    private static final TossPaymentProperties TEST =
        new TossPaymentProperties("toss","https://api.tosspayments.com","test_sk_dummy",null,null);
    private MockEnvironment environment() {
        var env = new MockEnvironment().withProperty("CARDHUB_REVIEW_CHECKOUT_ENABLED","true")
            .withProperty("spring.datasource.url","jdbc:postgresql://db:5432/foil_review?sslmode=verify-full")
            .withProperty("cardhub.security.cipher-provider","kms").withProperty("cardhub.storage.provider","s3")
            .withProperty("cardhub.auth.refresh-cookie-secure","true").withProperty("TOSS_SECURITY_KEY","b".repeat(64));
        env.setActiveProfiles("review","oauth");
        return env;
    }
    @Test void mockShippingAcceptsBrowserWaybills() {
        var tracking = new com.kant.cardhub.shipment.infrastructure.StubShipmentTrackingAdapter(java.time.Clock.systemUTC());
        assertThat(tracking.track("kr.cjlogistics","990000000001").status().name()).isEqualTo("DELIVERED");
        assertThat(tracking.track("kr.cjlogistics","980000000001").status().name()).isEqualTo("IN_TRANSIT");
    }
    @Test void cannotEnableTransfersOrUseProductionResources() {
        var review=new ReviewMode(environment(),TEST);
        assertThat(review.sandboxCheckout()).isTrue();
        assertThat(review.allowTransfers()).isFalse();
        var live=new TossPaymentProperties("toss",TEST.baseUrl(),"live_sk_dummy",null,null);
        assertThatIllegalStateException().isThrownBy(()->new ReviewMode(environment(),live));
        assertThatIllegalStateException().isThrownBy(()->new ReviewMode(environment()
            .withProperty("spring.datasource.url","jdbc:postgresql://db/foil_prod"),TEST));
        assertThatIllegalStateException().isThrownBy(()->new ReviewMode(environment()
            .withProperty("cardhub.release.pg-approved","true"),TEST));
        var mixed=environment();
        mixed.addActiveProfile("prod");
        assertThatIllegalStateException().isThrownBy(()->new ReviewMode(mixed,TEST));
        mixed.setActiveProfiles("prod");
        assertThatIllegalStateException().isThrownBy(()->new ReviewMode(mixed,TEST));
    }
}
