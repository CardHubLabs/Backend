package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.listing.application.ListingService;
import com.kant.cardhub.listing.domain.CardCondition;
import com.kant.cardhub.offer.application.OfferService;
import com.kant.cardhub.offer.domain.OfferDecision;
import com.kant.cardhub.order.application.OrderApplicationService;
import com.kant.cardhub.order.application.OrderConfirmationService;
import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import com.kant.cardhub.payment.application.*;
import com.kant.cardhub.payment.application.port.PaymentGateway;
import com.kant.cardhub.payment.domain.RefundStatus;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import com.kant.cardhub.advertising.*;
import com.kant.cardhub.user.application.VerificationController;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import com.kant.cardhub.catalog.domain.CardLanguage;
import com.kant.cardhub.listing.domain.Grading;
import com.kant.cardhub.order.api.OrderController.ShippingAddressRequest;
import com.kant.cardhub.market.reference.PrintingPrices;
import com.kant.cardhub.market.reference.ReferencePriceStore;
import com.kant.cardhub.market.reference.VerifiedPrices;
import com.kant.cardhub.market.reference.PriceGuide;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=${TEST_DB_URL}",
        "spring.datasource.username=${TEST_DB_USERNAME}",
        "spring.datasource.password=${TEST_DB_PASSWORD}",
        "cardhub.auth.oauth-success-url=https://review.foil.test/auth/callback",
        "cardhub.fee-waived=false", "cardhub.worker.enabled=false"
})
@ActiveProfiles("postgres-test")
@EnabledIfEnvironmentVariable(named="TEST_DB_URL", matches="jdbc:postgresql://(localhost|127[.]0[.]0[.]1):[0-9]+/[a-z_]+_test")
class ReleasePostgresTest {
    @Autowired AdAdminController ads;
    @Autowired AdMedia adMedia;
    @Autowired VerificationController verification;

    @Test
    void anonymousAdCallsAreStatelessAndContactAccessRequiresRoleAndAuditedReason() throws Exception {
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(web)
                .apply(springSecurity()).build();
        mvc.perform(get("/api/v1/ads/home?platform=WEB").header("User-Agent","Browser")
                .header("Authorization","Bearer malformed")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store")).andExpect(header().doesNotExist("Set-Cookie"));
        String buyerToken="Bearer "+authSessions.create(accounts.get(buyer),"web","127.0.0.1").accessToken();
        String adminToken="Bearer "+authSessions.create(accounts.get(admin),"web","127.0.0.1").accessToken();
        var contact=new AdAdminController.Contact("담당자","qa@foil.test","01000000000");
        UUID id=ads.createAdvertiser(admin,new AdAdminController.Advertiser("Brand","Company",contact,
                "https://foil.test/","",false,0)).data();
        String path="/api/v1/admin/advertisers/"+id;
        mvc.perform(get(path).header("Authorization",buyerToken)).andExpect(status().isForbidden());
        mvc.perform(get(path).header("Authorization",adminToken)).andExpect(status().isBadRequest());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options(path)
                .header("Origin","http://localhost:3000").header("Access-Control-Request-Method","GET")
                .header("Access-Control-Request-Headers","X-Access-Reason, Authorization")).andExpect(status().isOk());
        mvc.perform(get(path).header("Authorization",adminToken).header("X-Access-Reason","bad%0Ainput"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(path).header("Authorization",adminToken).header("X-Access-Reason",
                org.springframework.web.util.UriUtils.encode("계약 검토",java.nio.charset.StandardCharsets.UTF_8)))
                .andExpect(status().isOk());
        assertThat(state("select reason from admin_audit_logs where action='AD_CONTACT_READ' and target_id=?",id))
                .isEqualTo("계약 검토");
    }

    @Test
    void consentAndServerVerifiedChallengesAreVersionedBoundAndSingleUse() {
        var status=verification.eligibility(buyer,false).data();
        assertThat(status.privacyAccepted()).isFalse();
        var consent=new VerificationController.Consent(status.termsVersion(),status.privacyVersion(),true,true);
        assertThatThrownBy(()->verification.accept(buyer,new VerificationController.Consent(
                "expired",status.privacyVersion(),true,true))).isInstanceOf(BusinessException.class);
        assertThat(verification.accept(buyer,consent).data().privacyAccepted()).isTrue();
        verification.accept(buyer,consent);
        assertThat(db.queryForObject("select count(*) from privacy_acceptances where user_id=?",Integer.class,buyer)).isOne();
        var failed=verification.start(buyer).data();
        assertThat(verification.complete(buyer,failed.id(),new VerificationController.Proof("invalid")).data().status())
                .isEqualTo("FAILED");
        var start=verification.start(buyer).data();
        var proof=new VerificationController.Proof(start.testCode());
        assertThatThrownBy(()->verification.complete(seller,start.id(),proof)).isInstanceOf(BusinessException.class);
        assertThat(verification.complete(buyer,start.id(),proof).data().status()).isEqualTo("VERIFIED");
        assertThatThrownBy(()->verification.complete(buyer,start.id(),proof)).isInstanceOf(BusinessException.class);
        assertThat(verification.eligibility(buyer,false).data().verified()).isTrue();
        db.update("update users set birth_date=birth_date+1 where id=?",buyer);
        assertThat(verification.eligibility(buyer,false).data().verified()).isFalse();
        var expired=verification.start(buyer).data();
        db.update("update identity_verifications set expires_at=now()-interval '1 second' where id=?",expired.id());
        assertThat(verification.verification(buyer).data().status()).isEqualTo("EXPIRED");
        assertThatThrownBy(()->verification.complete(buyer,expired.id(),new VerificationController.Proof(expired.testCode())))
                .isInstanceOf(BusinessException.class);
    }

    private void transition(UUID id,String action,long version) {
        ads.transition(admin,id,action,new AdAdminController.Action(version,"테스트 검토"));
    }

    @Test
    void directBannersRequireReviewedAssetsPaymentAndOneTimeAnonymousEvents() throws Exception {
        var service=new AdDelivery(db,java.util.Set.of(AdDelivery.Platform.WEB));
        var contact=new AdAdminController.Contact("운영팀","owner@foil.test","01000000000");
        var owner=ads.createAdvertiser(admin,new AdAdminController.Advertiser("Foil","회사",contact,
                "https://foil.test","",true,0)).data();
        assertThat(state("select contact_ciphertext from advertisers where id=?",owner)).doesNotContain("owner@foil.test");
        assertThat(ads.advertiser(admin,owner,"계약 검토").data().toString()).contains("owner@foil.test");
        var image=adMedia.upload("image/png",new java.io.ByteArrayInputStream(png(1)));
        var now=java.time.Instant.now();
        var draft=new AdAdminController.Campaign(owner,null,"후원","테스트 광고",image,image,
                "https://foil.test/offer",java.util.Set.of(AdDelivery.Platform.WEB),now.minusSeconds(60),
                now.plusSeconds(3600),100000,0);
        assertThatThrownBy(()->ads.create(admin,new AdAdminController.Campaign(owner,null,"test","test",image,image,
                "https://foil.test@other.test",draft.platforms(),draft.startsAt(),draft.endsAt(),100000,0)))
                .isInstanceOf(BusinessException.class);
        var first=ads.create(admin,draft).data();
        var second=ads.create(admin,draft).data();
        try {
            for(UUID id:java.util.List.of(first,second)) {
                transition(id,"submit",1);
                transition(id,"approve",2);
                assertThat(ads.details(id).data().get("status").asString()).isEqualTo("SCHEDULED");
            }
            assertThat(service.issue(AdDelivery.Platform.WEB)).isNull();
            assertThatThrownBy(()->adMedia.image(image,false,"WEB")).isInstanceOf(BusinessException.class);
            transition(first,"payment-confirm",3);
            transition(first,"payment-confirm",3);
            transition(second,"payment-confirm",3);
            assertThat(adMedia.image(image,false,"WEB").getBody()).isNotEmpty();
            assertThat(service.issue(AdDelivery.Platform.IOS)).isNull();
            var issued=service.issue(AdDelivery.Platform.WEB);
            assertThat(issued.label()).isEqualTo("광고");
            service.record(issued.token(),false);
            service.record(issued.token(),false);
            service.record(issued.token(),true);
            service.record(issued.token(),true);
            var next=service.issue(AdDelivery.Platform.WEB);
            service.record(next.token(),true);
            for (UUID id:java.util.List.of(first,second)) {
                assertThat(db.queryForObject("select impressions from ad_daily_stats where campaign_id=?",Long.class,id)).isOne();
                assertThat(ads.report(id).getBody()).contains("WEB,1,1,100.00");
                transition(id,"pause",4);
            }
            assertThat(service.issue(AdDelivery.Platform.WEB)).isNull();
            transition(first,"resume",5);
            var pending=service.issue(AdDelivery.Platform.WEB);
            ads.edit(admin,first,new AdAdminController.Campaign(owner,null,"updated","alt",image,image,
                    draft.destination(),draft.platforms(),draft.startsAt(),draft.endsAt(),100000,6));
            assertThat(service.issue(AdDelivery.Platform.WEB)).isNull();
            service.record(pending.token(),true);
            assertThat(db.queryForObject("select clicks from ad_daily_stats where campaign_id=?",Long.class,first)).isOne();
            assertThatThrownBy(()->transition(first,"approve",6)).isInstanceOf(BusinessException.class);
            transition(first,"approve",7);
            assertThat(service.issue(AdDelivery.Platform.WEB)).isNotNull();
            ads.editAdvertiser(admin,owner,new AdAdminController.Advertiser("브랜드 수정","회사",contact,
                    "https://foil.test","",true,1));
            assertThat(service.issue(AdDelivery.Platform.WEB)).isNull();
            assertThatThrownBy(()->transition(first,"approve",8)).isInstanceOf(BusinessException.class);
            transition(first,"approve",9);
            db.update("update ad_campaigns set ends_at=now() where id=?",first);
            assertThat(service.issue(AdDelivery.Platform.WEB)).isNull();
            transition(second,"cancel",6);
            assertThat(ads.dashboard().data().toString()).contains("confirmed_krw");
        } finally {
            db.update("update advertisers set enabled=false where id=?",owner);
        }
    }

    @Autowired com.kant.cardhub.auth.application.MobileGrants grants;
    @Autowired com.kant.cardhub.mobile.MobileCheckout checkout;
    @Autowired com.kant.cardhub.mobile.MemberController members;
    @Autowired com.kant.cardhub.mobile.WithdrawalService withdrawals;
    @Autowired com.kant.cardhub.auth.application.AuthSessionService authSessions;
    @Autowired com.kant.cardhub.common.security.SensitiveDataCipher cipher;
    @Autowired com.kant.cardhub.mobile.AppReleasePolicy releases;

    @Test
    void firstAppleCallbackCreatesAUserAndOnlyReturnsAOneTimeHandoff() {
        String subject="apple-"+UUID.randomUUID();
        var principal=new org.springframework.security.oauth2.core.user.DefaultOAuth2User(
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("OAUTH2_USER")),
                java.util.Map.of("sub",subject),"sub");
        String ticket=com.kant.cardhub.auth.application.MobileGrants.random();
        String verifier=com.kant.cardhub.auth.application.MobileGrants.random();
        String state=com.kant.cardhub.auth.application.MobileGrants.random();
        db.update("""
            insert into mobile_grants(ticket_hash,platform,provider,challenge,client_state,expires_at)
            values(?,'IOS','apple',?,?,now()+interval '10 minutes')
            """,com.kant.cardhub.auth.application.TokenHash.sha256(ticket),
                com.kant.cardhub.auth.application.MobileGrants.challenge(verifier),state);
        grants.open(ticket,"apple");
        assertThatThrownBy(()->grants.open(ticket,"apple")).isInstanceOf(BusinessException.class);
        var response=grants.authorized(ticket,"apple",principal,"sample-provider-credential");
        assertThat(response.location()).startsWith("https://review.foil.test/app/login?code=")
                .endsWith("&state="+state).doesNotContain(ticket,"credential",subject,"accessToken","refreshToken");
        var id=db.queryForObject("select user_id from social_accounts where provider='APPLE' and provider_subject=?",
                UUID.class,subject);
        assertThat(state("select ciphertext from apple_credentials where user_id=?",id)).doesNotContain("sample-provider-credential");
        String code=response.location().split("code=")[1].split("&")[0];
        var exchange=grants.exchange(code,verifier,state,null,new org.springframework.mock.web.MockHttpServletRequest());
        assertThat(exchange.linked()).isFalse();
        assertThat(exchange.tokens().accessToken()).isNotBlank();
        assertThatThrownBy(()->grants.authorized(ticket,"apple",principal,"sample-provider-credential"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void appCancellationOnlyUsesTheMatchingOpenedGrantOnce() {
        String ticket=com.kant.cardhub.auth.application.MobileGrants.random();
        String state=com.kant.cardhub.auth.application.MobileGrants.random();
        db.update("""
            insert into mobile_grants(ticket_hash,platform,provider,challenge,client_state,expires_at)
            values(?,'IOS','apple',?,?,now()+interval '10 minutes')
            """,com.kant.cardhub.auth.application.TokenHash.sha256(ticket),state,state);
        assertThat(grants.failed(ticket,"apple",true)).isNull();
        grants.open(ticket,"apple");
        assertThat(grants.failed(ticket,"google",true)).isNull();
        assertThat(grants.failed(ticket,"apple",true)).isEqualTo(
            "https://review.foil.test/app/login?error=access_denied&state="+state);
        assertThat(grants.failed(ticket,"apple",false)).isNull();
    }

    @Test
    void appCompatibilityDoesNotChangeTheWebPolicy() {
        try {
            db.update("""
                update app_releases set features_enabled=true,min_build=5,recommended_build=8,
                    store_url='https://play.google.com/store/apps/details?id=example.foil' where platform='ANDROID'
                """);
            assertThat(releases.allowed("ANDROID","4")).isFalse();
            assertThat(releases.allowed("ANDROID","5")).isTrue();
            db.update("update app_releases set maintenance=true where platform='ANDROID'");
            assertThat(releases.allowed("ANDROID","8")).isFalse();
            assertThat(draft(null)).isNotNull();
        } finally {
            db.update("""
                update app_releases set features_enabled=false,min_build=1,recommended_build=1,
                    store_url=null,maintenance=false where platform='ANDROID'
                """);
        }
    }

    @Test
    void appleRevocationIsQueuedOnlyAfterWithdrawalAndRetriesWithoutUndoingIt() {
        var apple=org.mockito.Mockito.mock(com.kant.cardhub.auth.application.AppleIdentity.class);
        org.mockito.Mockito.when(apple.enabled()).thenReturn(true);
        org.mockito.Mockito.doThrow(new IllegalStateException()).doNothing().when(apple).revoke("sample-refresh");
        var encrypted=cipher.encrypt("sample-refresh");
        db.update("insert into apple_credentials(user_id,ciphertext,key_version) values(?,?,?)",
                buyer,encrypted.ciphertext(),encrypted.keyVersion());
        var worker=new com.kant.cardhub.mobile.IdentityWorker(db,withdrawals,cipher,apple,null);
        assertThat(worker.revokeOne()).isFalse();
        assertThat(withdrawals.request(buyer).status()).isEqualTo("COMPLETED");
        assertThatThrownBy(worker::revokeOne).isInstanceOf(IllegalStateException.class);
        assertThat(state("select retries from apple_credentials where user_id=?",buyer)).isEqualTo("1");
        db.update("update apple_credentials set revoke_after=now() where user_id=?",buyer);
        assertThat(worker.revokeOne()).isTrue();
        assertThat(state("select count(*) from apple_credentials where user_id=?",buyer)).isEqualTo("0");
    }

    @Test
    void simultaneousOrderRequestsReturnOneReservation() throws Exception {
        var input=new com.kant.cardhub.order.api.OrderController.SingleOrderRequest(listing,null,"Seoul test address");
        var start=new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Callable<UUID> request=()->{
            start.await(10,java.util.concurrent.TimeUnit.SECONDS);
            return orderApi.createSingle(buyer,input,"double-tap").data().id();
        };
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first=pool.submit(request);
            var second=pool.submit(request);
            assertThat(first.get(20,java.util.concurrent.TimeUnit.SECONDS))
                    .isEqualTo(second.get(20,java.util.concurrent.TimeUnit.SECONDS));
        }
        assertThat(state("select count(*) from orders where buyer_id=?",buyer)).isEqualTo("1");
    }

    @Test
    void mobileOrderRetryDoesNotReserveAgainOrMixUpPaymentAttempts() {
        var input = new com.kant.cardhub.order.api.OrderController.SingleOrderRequest(listing,null,"Seoul test address");
        var order=orderApi.createSingle(buyer,input,"retry-1").data();
        assertThat(orderApi.createSingle(buyer,input,"retry-1").data().id()).isEqualTo(order.id());
        assertThatThrownBy(()->orderApi.createSingle(buyer,
                new com.kant.cardhub.order.api.OrderController.SingleOrderRequest(listing,null,"changed address"),
                "retry-1")).isInstanceOf(BusinessException.class);
        var attempt=checkout.attempt(buyer,order.id()).data();
        assertThat(checkout.attempt(buyer,order.id()).data()).isEqualTo(attempt);
        checkout.requireMatchingAttempt(buyer,order.id(),attempt.idempotencyKey());
        assertThatThrownBy(()->checkout.requireMatchingAttempt(seller,order.id(),attempt.idempotencyKey()))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->checkout.attempt(seller,order.id())).isInstanceOf(SecurityException.class);
        orders.cancel(buyer,order.id());
        assertThatThrownBy(()->checkout.attempt(buyer,order.id())).isInstanceOf(BusinessException.class);
    }

    @Test
    void blockedShopIsHiddenOnlyForTheViewerAndCannotReceiveOrders() throws Exception {
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(web)
                .apply(springSecurity()).build();
        String shopPath="/api/v1/sellers/"+seller;
        String bearer="Bearer "+authSessions.create(accounts.get(buyer),"web","127.0.0.1").accessToken();
        shop.follow(buyer,seller);
        members.block(buyer,seller);
        members.block(buyer,seller);
        assertThat(members.blocks(buyer,0).data()).hasSize(1);
        mvc.perform(get(shopPath).header("Authorization",bearer)).andExpect(status().isNotFound());
        mvc.perform(get(shopPath)).andExpect(status().isOk());
        assertThatThrownBy(()->listings.detail(listing,buyer)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->draft(null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->shop.follow(buyer,seller)).isInstanceOf(BusinessException.class);
        members.unblock(buyer,seller);
        mvc.perform(get(shopPath).header("Authorization",bearer)).andExpect(status().isOk());
        var order=draft(null);
        pay(order);
        members.block(seller,buyer);
        shipping.register(seller,order.getId(),"kr.cjlogistics","1"+System.nanoTime());
        assertThat(state("select status from orders where id=?",order.getId())).isEqualTo("SHIPPED");
    }

    @Test
    void pendingWithdrawalCanBeCancelledOrCompletedAfterTheOrderCloses() {
        var order=draft(null);
        assertThat(withdrawals.request(buyer).status()).isEqualTo("PENDING");
        withdrawals.cancel(buyer);
        assertThat(withdrawals.status(buyer).status()).isEqualTo("NONE");
        withdrawals.request(buyer);
        assertThatThrownBy(()->orders.createSingle(buyer,anotherListing(seller),null,"Seoul test address"))
                .isInstanceOf(BusinessException.class);
        orders.cancel(buyer,order.getId());
        assertThat(withdrawals.completeOne()).isTrue();
        assertThat(state("select status from users where id=?",buyer)).isEqualTo("WITHDRAWN");
        assertThat(state("select count(*) from withdrawal_requests where user_id=?",buyer)).isEqualTo("0");
    }

    @Test
    void oneTimeCodeUsesProofAndMobileSessionsAreIsolatedFromWebCookies() throws Exception {
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(web)
                .apply(springSecurity()).build();
        var verifier="a".repeat(64);
        var code=com.kant.cardhub.auth.application.MobileGrants.random();
        var state=com.kant.cardhub.auth.application.MobileGrants.random();
        db.update("""
            insert into mobile_grants(ticket_hash,platform,provider,challenge,client_state,code_hash,login_user,expires_at)
            values(?,'IOS','google',?,?,?,?,now()+interval '1 minute')
            """,com.kant.cardhub.auth.application.TokenHash.sha256(state),
                com.kant.cardhub.auth.application.MobileGrants.challenge(verifier),state,
                com.kant.cardhub.auth.application.TokenHash.sha256(code),buyer);
        var body=json.writeValueAsString(java.util.Map.of("code",code,"state",state,"codeVerifier",verifier));
        var path="/api/v1/auth/mobile/exchange";
        mvc.perform(post(path).contentType("application/json").content(body.replace(verifier,"b".repeat(64))))
                .andExpect(status().isUnauthorized());
        var response=mvc.perform(post(path).contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(header().doesNotExist("Set-Cookie")).andReturn().getResponse();
        mvc.perform(post(path).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        var tokens=json.readTree(response.getContentAsString()).path("data").path("tokens");
        String bearer="Bearer "+tokens.path("accessToken").asString();
        String refresh=tokens.path("refreshToken").asString();
        assertThatThrownBy(()->authSessions.reissue(refresh,null,null)).isInstanceOf(BusinessException.class);
        assertThat(releases.allowed("IOS","1")).isFalse();
        mvc.perform(post("/api/v1/orders").header("Authorization",bearer).header("X-App-Build","1"))
                .andExpect(status().isConflict());
        UUID device=UUID.randomUUID();
        String token="fake-device-"+device;
        mvc.perform(put("/api/v1/users/me/devices/"+device).header("Authorization",bearer)
                .contentType("application/json").content(json.writeValueAsString(java.util.Map.of("token",token))))
                .andExpect(status().is2xxSuccessful());
        assertThat(state("select ciphertext from push_devices where id=?",device)).doesNotContain(token);
        var rotated=authSessions.refreshMobile(refresh,"changed network","127.0.0.2");
        assertThatThrownBy(()->authSessions.refreshMobile(refresh,"changed again","127.0.0.3")).isInstanceOf(BusinessException.class);
        db.update("""
            insert into notifications(id,user_id,type,title,message,reference_type,reference_id,dedupe_key)
            select gen_random_uuid(),?,kind,'private','private','ORDER',?,gen_random_uuid()::text
            from (values ('PAYMENT_DONE'),('PRICE_ALERT')) x(kind)
            """,buyer,listing);
        assertThat(state("select count(*) from push_outbox where device_id=?",device)).isEqualTo("1");
        var worker=new com.kant.cardhub.mobile.PushWorker(db,(value,data)->{
            assertThat(value).isEqualTo(token);
            assertThat(data).doesNotContainValue("private");
            return com.kant.cardhub.mobile.PushGateway.Result.UNREGISTERED;
        },cipher,null);
        assertThat(worker.sendOne()).isTrue();
        assertThat(state("select count(*) from push_devices where id=?",device)).isEqualTo("0");
        authSessions.logoutMobile(rotated.refreshToken());
        mvc.perform(get("/api/v1/users/me/sessions").header("Authorization",bearer)).andExpect(status().isUnauthorized());
    }

    @Autowired JdbcTemplate db;
    @Autowired VerifiedPrices verified;
    @Autowired BidController bids;
    @Autowired DiscoveryController discovery;
    @Autowired com.kant.cardhub.notification.application.ListingEngagementService engagement;

    @Test
    void bidsUseExactVariantAndMinimumRawConditionWithoutReserving() {
        UUID variant=UUID.fromString("40000000-0000-0000-0000-000000000001");
        UUID card=db.queryForObject("select card_id from card_variants where id=?",UUID.class,variant);
        var raw=com.kant.cardhub.listing.domain.CardCondition.NEAR_MINT;
        var bid=bids.create(buyer,new BidController.Request(variant,raw,null,null,null,10000)).data();
        assertThat(bids.top(card,variant,raw,null,null,null).data().price()).isEqualTo(10000);
        assertThat(bids.top(card,variant,null,"PSA","10",null).data()).isNull();
        assertThatThrownBy(()->bids.cancel(seller,bid.id())).isInstanceOf(BusinessException.class);
        db.update("update listings set card_condition='LIGHT_PLAYED' where id=?",listing);
        engagement.onPublished(listing,variant,seller,10000);
        String key="bid:"+listing+":"+buyer;
        String count="select count(*) from notifications where dedupe_key=?";
        assertThat(db.queryForObject(count,Integer.class,key)).isZero();
        db.update("update listings set card_condition='MINT' where id=?",listing);
        engagement.onPublished(listing,variant,seller,10000);
        engagement.onPublished(listing,variant,seller,10000);
        assertThat(db.queryForObject(count,Integer.class,key)).isEqualTo(1);
        assertThat(state("select status from listings where id=?",listing)).isEqualTo("ACTIVE");
        bids.cancel(buyer,bid.id());
        assertThat(bids.mine(buyer,0).data().getFirst().status()).isEqualTo("CANCELLED");
    }

    @Test
    void anonymousActivityRejectsContactsAndCountsUniqueViewers() throws Exception {
        var device=UUID.randomUUID();
        var body="""
                {"deviceId":"%s","events":[{"type":"LISTING_VIEW","listingId":"%s"},
                 {"type":"SEARCH","query":"%s010-0000-0000","resultCount":0},
                 {"type":"SEARCH","query":"%s@example.org"},{"type":"SELL_BLOCKED","fields":"price,private"},
                 {"type":"SEARCH","query":"피카츄","resultCount":2}]}
                """.formatted(device,listing,"a".repeat(41),"b".repeat(40));
        for(int i=0;i<2;i++) {
            var post=new org.springframework.mock.web.MockHttpServletRequest();
            post.setContent(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            discovery.collect(post);
        }
        assertThat(db.queryForObject("select count(*) from discovery_events where device=sha256(uuid_send(?))",Integer.class,device)).isEqualTo(3);
        assertThat(discovery.stats(seller,listing).data().viewers7d()).isEqualTo(1);
        assertThatThrownBy(()->discovery.stats(buyer,listing)).isInstanceOf(BusinessException.class);
        assertThat(discovery.funnel().data()).containsKeys("payments","blocked");
    }
    @Autowired CertificateController certificates;

    @Test
    void psaChecksDoNotHideListingsOrConfuseAnOutageWithMismatch() throws Exception {
        String cert=Long.toString(100000000L+Math.abs(System.nanoTime()%900000000L));
        db.update("""
            update listings set card_condition=null,grading_company='PSA',grading_grade='10',grading_cert_number=? where id=?
            """,cert,listing);
        var enabled=new CertificateService(db,"test");
        assertThat(enabled.lookup(listing,"PSA",cert).status()).isEqualTo("PENDING");
        var disabled=new CertificateService(db,"");
        assertThat(disabled.lookup(listing,"PSA",cert).status()).isEqualTo("UNAVAILABLE");
        assertThat(disabled.lookup(listing,"PSA",cert).lookupUrl()).contains(cert);
        assertThat(CertificateWorker.parse(cert,json.readTree("{}")).status()).isEqualTo("UNAVAILABLE");
        var response=json.readTree("""
            {"PSACert":{"CertNumber":"%s","CardGrade":"GEM MT 10","ItemStatus":"Deactivated"}}
            """.formatted(cert));
        assertThat(CertificateWorker.parse(cert,response).status()).isEqualTo("DEACTIVATED");
        db.update("update psa_records set state='FOUND',grade='MINT 9',checked_at=now() where cert=?",cert);
        var observed=enabled.lookup(null,"PSA",cert);
        assertThat(observed.status()).isEqualTo("MISMATCH");
        assertThat(observed.mismatch()).contains("grade");
        var proof=new OperationsController.Reason("확인");
        assertThatThrownBy(()->certificates.review(seller,listing,proof)).isInstanceOf(BusinessException.class);
        certificates.review(admin,listing,proof);
        assertThat(state("select count(*) from psa_warnings where listing_id=?",listing)).isEqualTo("0");
        db.update("update psa_records set state='DEACTIVATED' where cert=?",cert);
        assertThat(state("select count(*) from psa_warnings where listing_id=?",listing)).isEqualTo("1");
        assertThat(state("select status from listings where id=?",listing)).isEqualTo("ACTIVE");
    }

    @Autowired ShopController shop;
    @Autowired OperationsSearch search;
    @Autowired com.kant.cardhub.catalog.application.CatalogService catalog;
    @Autowired com.kant.cardhub.market.api.MarketController market;
    @Autowired com.kant.cardhub.order.api.OrderController orderApi;
    @Autowired AddressController addresses;
    @Autowired CaseController cases;
    @Autowired CollectionService collection;
    @Autowired ReconciliationService reconciliation;
    @Autowired com.kant.cardhub.market.application.MarketSegments segments;
    @Autowired PrintingPrices mappings;
    @Autowired ReferencePriceStore references;
    @Autowired tools.jackson.databind.ObjectMapper json;
    @Autowired com.kant.cardhub.alert.application.PriceAlertService alerts;
    @Autowired com.kant.cardhub.storage.application.UploadService uploads;
    @Autowired com.kant.cardhub.storage.infrastructure.LocalObjectStorageAdapter storage;
    static final UUID ANCHOR=UUID.fromString("40000000-0000-0000-0000-000000000001");
    @Autowired SellerService sellers;
    @Autowired OfferService offers;
    @Autowired ListingService listings;
    @Autowired OrderApplicationService orders;
    @Autowired OrderConfirmationService confirmation;
    @Autowired OrderRepository repository;
    @Autowired PaymentPreparationService preparation;
    @Autowired PaymentFinalizationService finalization;
    @Autowired RefundRequestService requests;
    @Autowired com.kant.cardhub.payment.application.PaymentApplicationService payments;
    @Autowired com.kant.cardhub.payment.application.RefundProcessingService processor;
    @Autowired RefundTransactionService refunds;
    @Autowired SettlementService settlements;
    @Autowired TransactionTemplate tx;
    @Autowired MarketAudit marketAudit;
    @Autowired SupportService support;
    @Autowired com.kant.cardhub.user.application.UserService accounts;
    @Autowired com.kant.cardhub.notification.application.NotificationService notifications;

    @Test
    void lateShippingNotifiesEachPartyOnceAndPreventsWithdrawalDuringSale() {
        Order order = draft(null);
        pay(order);
        assertThatThrownBy(() -> accounts.withdraw(seller)).isInstanceOf(BusinessException.class);
        var worker = new MarketplaceWorker(db,notifications,accounts);
        db.update("update orders set ship_by=now()+interval '2 hours' where id=?",order.getId());
        tx.executeWithoutResult(ignored -> {worker.notifyDeadlines();worker.notifyDeadlines();});
        assertThat(state("select count(*) from notifications where reference_id=? and type='SHIPMENT_DUE'",order.getId())).isEqualTo("1");
        db.update("update orders set ship_by=now()-interval '1 hour' where id=?",order.getId());
        tx.executeWithoutResult(ignored -> {
            worker.notifyOverdue();
            worker.notifyOverdue();
        });
        assertThat(db.queryForObject("""
            select count(*) from notifications where reference_id=? and type='SHIPMENT_OVERDUE'
            """,Long.class,order.getId())).isEqualTo(2);
        shipping.register(seller,order.getId(),"kr.cjlogistics","1"+System.nanoTime());
        assertThat(state("select status from orders where id=?",order.getId())).isEqualTo("SHIPPED");
    }

    @Test
    void withdrawalRedactsContactAndAccountDataAndRetiresTheAccount() {
        accounts.withdraw(seller);
        assertThat(state("select email_ciphertext from seller_profiles where user_id=?",seller)).isEmpty();
        assertThat(state("select account_ciphertext from payout_accounts where seller_id=?",seller)).isEmpty();
        assertThatThrownBy(() -> sellers.inspect(admin,seller,"withdrawn")).isInstanceOf(BusinessException.class);
    }

    @Test
    void refundBeforePayoutReversesTheHeldAmountAndExcludesTheTrade() {
        Order order = draft(null);
        UUID id = confirm(order);
        var refund = requests.adminRefund(admin,order.getId(),"분쟁 환불");
        assertThat(state("select status from settlements where id=?",id)).isEqualTo("HELD");
        refunds.prepare(refund.getId());
        var ok = PaymentGateway.PaymentGatewayResult.approved("CANCELED",Instant.now());
        refunds.finalizeRefund(refund.getId(),1,ok);
        assertThat(state("select status from settlements where id=?",id)).isEqualTo("REVERSED");
        assertThat(db.queryForObject("select excluded from trades where order_id=?",Boolean.class,order.getId())).isTrue();
        assertThatThrownBy(() -> settlements.change(admin,id,SettlementService.Action.PAY,
                new SettlementService.Receipt("test-"+id,12500,profile.accountId()),null)).isInstanceOf(BusinessException.class);
    }

    @Autowired org.springframework.web.context.WebApplicationContext web;

    @Test
    void sensitiveRoutesRequireAdminAndSelfReadIsMasked() throws Exception {
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(web)
                .apply(springSecurity()).build();
        var member = org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                .user(seller.toString()).roles("USER");
        var operator = org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                .user(admin.toString()).roles("ADMIN");
        mvc.perform(get("/api/v1/users/me/seller")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/events").contentType("text/plain")
            .header("Authorization","Bearer unrelated")
            .content("{\"deviceId\":\""+UUID.randomUUID()+"\",\"events\":[]}")).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/listings/"+listing+"/stats")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/admin/listings/"+listing).with(operator)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.images").isArray()).andExpect(jsonPath("$.data.card_condition").value("NEAR_MINT"));
        mvc.perform(get("/api/v1/search/popular")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/selling-policy")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/admin/settlement-batches/"+UUID.randomUUID()).with(member)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/market/cards/"+ANCHOR+"/reference-prices/by-segment"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.variantId").value(ANCHOR.toString()))
                .andExpect(jsonPath("$.data.segments").isArray());
        var order=draft(null);
        var pathOrder="/api/v1/admin/orders/"+order.getId();
        mvc.perform(get(pathOrder).with(member)).andExpect(status().isForbidden());
        mvc.perform(get(pathOrder).with(operator)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.order.orderNo").value(order.getOrderNo()))
                .andExpect(jsonPath("$.data.order.shippingAddress").doesNotExist())
                .andExpect(jsonPath("$.data.order.shippingAddressSnapshot").doesNotExist());
        mvc.perform(get("/api/v1/market/cards/batch?variantIds="+ANCHOR)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/market/reference-prices/batch?variantIds="+ANCHOR)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/users/me/listings?status=BAD").with(member)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/listings").with(member).contentType("text/plain").content("invalid"))
                .andExpect(status().isUnsupportedMediaType());
        orders.cancel(buyer,order.getId());
        var verify="/api/v1/admin/verified-prices/"+ANCHOR+"/editions/EN";
        mvc.perform(put(verify).with(member).contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(put(verify).with(operator).contentType("application/json").content("""
                {"gradingCompany":"PSA","grade":"10","amount":-100,"currency":"KRW","sourceName":"","priceDate":"2026-12-10"}
                """)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/users/me/seller").with(member)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lastFour").value("7890"))
                .andExpect(jsonPath("$.data.number").doesNotExist())
                .andExpect(jsonPath("$.data.phone").doesNotExist());
        for (String path : java.util.List.of("sellers","settlements","certificate-reviews","audit-logs","support","verified-prices","work-queue","trades",
                "listings/"+listing,"verified-prices/"+ANCHOR+"/editions/EN")) {
            mvc.perform(get("/api/v1/admin/"+path).with(member)).andExpect(status().isForbidden());
            mvc.perform(get("/api/v1/admin/"+path).with(operator)).andExpect(status().isOk());
        }
        mvc.perform(post("/api/v1/admin/sellers/"+seller+"/inspect").with(member)
                .contentType("application/json").content("{\"reason\":\"test\"}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/users/me/seller/verification").with(member)
                .contentType("application/json").content("""
                    {"sellerType":"BUSINESS","phone":"01012345678","email":"a@example.test"}
                    """)).andExpect(status().isBadRequest());
    }

    @Test
    void disputesFreezePayoutUntilASeparateAuditedRelease() {
        Order order = draft(null);
        UUID payout = confirm(order);
        var request = new SupportService.Request(SupportService.Category.DAMAGED,order.getId(),null,null,"파손");
        assertThatThrownBy(() -> support.create(seller,request)).isInstanceOf(SecurityException.class);
        UUID ticket = support.create(buyer,request);
        assertThatThrownBy(() -> support.create(buyer,request)).isInstanceOf(IllegalStateException.class);
        assertThat(support.list(seller,0)).extracting(row -> row.get("id")).containsExactly(ticket);
        assertThat(state("select status from settlements where id=?",payout)).isEqualTo("HELD");
        assertThatThrownBy(() -> settlements.change(admin,payout,SettlementService.Action.RELEASE,null,"검토"))
                .isInstanceOf(BusinessException.class);
        support.resolve(admin,ticket,"구매자가 거래 진행에 동의했습니다.");
        assertThat(support.list(buyer,0).getFirst().get("reply")).isNotNull();
        assertThat(state("select status from settlements where id=?",payout)).isEqualTo("HELD");
        settlements.change(admin,payout,SettlementService.Action.RELEASE,null,"양측 합의");
        assertThat(state("select status from settlements where id=?",payout)).isEqualTo("SCHEDULED");
    }

    @Test
    void disputeBlocksBothAutomaticAndBuyerConfirmation() {
        Order order = draft(null);
        pay(order);
        tx.executeWithoutResult(unused -> {
            var o = repository.findByIdForUpdate(order.getId()).orElseThrow();
            o.markShipped(seller,Instant.now());
            o.markDelivered(Instant.now());
        });
        support.create(buyer,new SupportService.Request(SupportService.Category.FAKE,order.getId(),null,null,"위조 의심"));
        assertThatThrownBy(() -> confirmation.confirm(buyer,order.getId())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> confirmation.autoConfirm(order.getId())).isInstanceOf(IllegalStateException.class);
        assertThat(settlements.list(seller,0)).isEmpty();
    }

    UUID seller, buyer, admin, listing;
    SellerService.Profile profile;

    private UUID user(String role) {
        UUID id = UUID.randomUUID();
        db.update("""
            insert into users(id,nickname,role,status,birth_date,terms_agreed_at,created_at,updated_at)
            values(?,?,?,'ACTIVE',date '1990-01-01',now(),now(),now())
            """,id,"u"+id.toString().substring(0,10),role);
        return id;
    }

    @BeforeEach
    void fixture() {
        seller = user("USER");
        buyer = user("USER");
        admin = user("ADMIN");
        sellers.apply(seller,new SellerService.Application("INDIVIDUAL","01000001234","test@example.test"));
        profile = sellers.account(seller,new SellerService.Account("테스트은행","1234567890","테스트"));
        listing = UUID.randomUUID();
        db.update("""
            insert into listings(id,seller_id,card_variant_id,card_condition,price,shipping_fee,status,version,created_at,updated_at)
            values(?,?,'40000000-0000-0000-0000-000000000001','NEAR_MINT',10000,3000,'ACTIVE',0,now(),now())
            """,listing,seller);
        assertThatThrownBy(() -> draft(null)).isInstanceOf(BusinessException.class);
        assertThat(db.queryForObject("select count(*) from available_listings where id=?",Long.class,listing)).isZero();
        var evidence = sellers.inspect(admin,seller,"본인 확인");
        assertThat(evidence.number()).isEqualTo("1234567890");
        assertThat(db.queryForObject("select account_ciphertext from payout_accounts where seller_id=?",String.class,seller))
                .doesNotContain("1234567890");
        var review = new SellerService.Review(profile.verificationId(),profile.accountId(),true,true,"QA-TEST");
        assertThatThrownBy(() -> sellers.verify(seller,seller,review)).isInstanceOf(BusinessException.class);
        assertThat(sellers.verify(admin,seller,review).ready()).isTrue();
    }

    @Test
    void unavailableListingCannotBeSoldAfterApprovalIsWithdrawn() {
        assertThat(db.queryForObject("select count(*) from available_listings where id=?",Long.class,listing)).isOne();
        var order=draft(null);
        db.update("update payout_accounts set verified_at=null where seller_id=?",seller);
        assertThatThrownBy(()->pay(order)).isInstanceOf(BusinessException.class);
        orders.cancel(buyer,order.getId());
        assertThat(state("select status from listings where id=?",listing)).isEqualTo("HIDDEN");
    }

    private UUID anotherListing(UUID owner) {
        var id=UUID.randomUUID();
        db.update("""
            insert into listings(id,seller_id,card_variant_id,card_condition,price,shipping_fee,status,version,created_at,updated_at)
            values(?,?,?,'NEAR_MINT',14000,0,'ACTIVE',0,now(),now())
            """,id,owner,ANCHOR);
        return id;
    }

    @Test
    void simultaneousOrdersCannotBypassOnePendingOrderPerSeller() throws Exception {
        var start=new java.util.concurrent.CyclicBarrier(2);
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var jobs=List.of(listing,anotherListing(seller)).stream().map(id->pool.submit(()->{
                start.await(5,java.util.concurrent.TimeUnit.SECONDS);
                try {
                    orders.createSingle(buyer,id,null,"Seoul test address");
                    return "CREATED";
                } catch (BusinessException ex) {
                    return ex.errorCode().name();
                }
            })).toList();
            var results=new java.util.ArrayList<String>();
            for (var job:jobs) results.add(job.get(15,java.util.concurrent.TimeUnit.SECONDS));
            assertThat(results).containsExactlyInAnyOrder("CREATED","RESERVATION_LIMIT_EXCEEDED");
        }
    }

    @Test
    void fivePendingOrdersAcrossDifferentSellersBlockTheSixth() {
        var pending=draft(null);
        for (int i=1;i<5;i++) {
            var owner=user("USER");
            com.kant.cardhub.SellerFixture.verified(db,owner);
            orders.createSingle(buyer,anotherListing(owner),null,"Seoul test address");
        }
        UUID other=user("USER");
        com.kant.cardhub.SellerFixture.verified(db,other);
        UUID sixth=anotherListing(other);
        assertThatThrownBy(()->orders.createSingle(buyer,sixth,null,"Seoul test address"))
                .isInstanceOfSatisfying(BusinessException.class,
                    e->assertThat(e.errorCode().name()).isEqualTo("RESERVATION_LIMIT_EXCEEDED"));
        pay(pending);
        assertThat(orders.createSingle(buyer,sixth,null,"Seoul test address")).isNotNull();
    }

    @Test
    void sellerAndCheckoutFailuresDoNotCountAsBuyerCancellations() {
        for(int n=0;n<5;n++) {
            var order=draft(null);
            db.update("update users set shop_paused=true where id=?",seller);
            orders.cancel(buyer,order.getId());
            db.update("update users set shop_paused=false where id=?",seller);
            assertThat(state("select unpaid_cause from orders where id=?",order.getId())).isEqualTo("SELLER_NOT_READY");
        }
        assertThat(state("select count(*) from orders where buyer_id=? and unpaid_ended_at is not null",buyer)).isEqualTo("0");
        assertThat(draft(null)).isNotNull();
    }

    @Test
    void repeatedPairAndDoubleAnExactSegmentMedianFlagWithoutHoldingPayment() {
        UUID variant=UUID.randomUUID();
        db.update("""
            insert into card_variants(id,card_id,language,version,version_type,print_type,is_listable,created_at,updated_at)
            select ?,card_id,'EN',?,'NORMAL','UNKNOWN',true,now(),now() from card_variants where id=?
            """,variant,variant.toString(),ANCHOR);
        db.update("update listings set card_variant_id=? where id=?",variant,listing);
        confirm(draft(null));
        listing=anotherListing(seller);
        db.update("update listings set card_variant_id=?,card_condition='MINT',price=50000 where id=?",variant,listing);
        var different=draft(null);
        confirm(different);
        assertThat(state("select count(*) from trade_watch where order_id=?",different.getId())).isEqualTo("0");
        listing=anotherListing(seller);
        db.update("update listings set card_variant_id=?,price=20000 where id=?",variant,listing);
        var third=draft(null);
        var payout=confirm(third);
        assertThat(state("select reasons from trade_watch where order_id=?",third.getId())).isEqualTo("REPEAT_PAIR,PRICE_2X");
        assertThat(state("select status from settlements where id=?",payout)).isEqualTo("SCHEDULED");
        assertThat(settlements.list(seller,0)).allSatisfy(row->assertThat(row.get("watch_reasons")).isNull());
        workQueue.reviewWatch(admin,third.getId(),new OperationsController.Reason("실물과 금액 검토"));
        assertThat(state("select reviewed_by from trade_watch where order_id=?",third.getId())).isEqualTo(admin.toString());
    }

    @Test
    void repeatedCancellationsBlockOnlyNewReservationsForOneHour() {
        for (int n=0;n<5;n++) {
            var order=draft(null);
            assertThat(repository.atReservationLimit(buyer,seller)).isTrue();
            orders.cancel(buyer,order.getId());
        }
        assertThatThrownBy(()->draft(null)).isInstanceOfSatisfying(BusinessException.class,
            e->assertThat(e.errorCode().name()).isEqualTo("RESERVATION_COOLDOWN"));
        db.update("update orders set unpaid_ended_at=unpaid_ended_at-interval '61 minutes' where buyer_id=?",buyer);
        assertThat(draft(null)).isNotNull();
    }

    @Autowired com.kant.cardhub.payment.application.PaymentReviewService paymentReview;

    @Test
    void confirmedRefundFailureRestoresOrderAndPermitsRetry() {
        var order=draft(null);
        pay(order);
        UUID id=requests.cancelSale(seller,order.getId(),"재고 확인").getId();
        for(int i=0;i<10;i++) {
            refunds.prepare(id);
            refunds.finalizeRefund(id,1,PaymentGateway.PaymentGatewayResult.unknown("TIMEOUT"));
        }
        assertThatThrownBy(()->paymentReview.refundFailure(buyer,id,1,10,"PG-01","거절")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(()->paymentReview.refundFailure(admin,id,1,9,"PG-01","거절")).isInstanceOf(IllegalStateException.class);
        paymentReview.refundFailure(admin,id,1,10,"PG-01","전액 승인 유지");
        assertThat(state("select status from orders where id=?",order.getId())).isEqualTo("PAID");
        assertThat(requests.cancelSale(seller,order.getId(),"재요청").getAttempt()).isEqualTo(2);
    }

    @Autowired com.kant.cardhub.admin.application.AdminService adminService;
    @Autowired WorkQueueController workQueue;

    @Test
    void suspendedSellerCanReceiveOnlyAnIndividuallyReleasedPayout() {
        var order=draft(null);
        var payout=confirm(order);
        adminService.suspendUser(admin,seller);
        assertThatThrownBy(()->settlements.change(admin,payout,SettlementService.Action.RELEASE,null,"no review"))
            .isInstanceOf(BusinessException.class);
        workQueue.resolve(admin,order.getId(),new OperationsController.Reason("거래 확인"));
        settlements.change(admin,payout,SettlementService.Action.RELEASE,null,"본인 및 계좌 확인");
        settlements.change(admin,payout,SettlementService.Action.CLAIM,null,null);
        assertThat(state("select status from users where id=?",seller)).isEqualTo("SUSPENDED");
    }

    @Test
    void suspensionFreezesPayoutUntilBothReviewsComplete() {
        var order=draft(null);
        UUID payout=confirm(order);
        adminService.suspendUser(admin,seller);
        assertThat(state("select status from settlements where id=?",payout)).isEqualTo("HELD");
        adminService.activateUser(admin,seller);
        assertThatThrownBy(()->settlements.change(admin,payout,SettlementService.Action.RELEASE,null,"해제"))
                .isInstanceOf(BusinessException.class);
        workQueue.resolve(admin,order.getId(),new OperationsController.Reason("확인 완료"));
        settlements.change(admin,payout,SettlementService.Action.RELEASE,null,"이상 없음");
        assertThat(state("select status from settlements where id=?",payout)).isEqualTo("SCHEDULED");
    }

    @Test
    void blockingASoldListingFreezesPayoutEvenAfterTheListingIsCleared() {
        var order=draft(null);
        var payout=confirm(order);
        adminService.blockListing(admin,listing,"진품 여부 확인");
        assertThat(cases.listing(listing).data()).containsEntry("order_id",order.getId())
                .containsEntry("settlement_id",payout).containsEntry("risk_review_required",true);
        assertThat(state("select status from settlements where id=?",payout)).isEqualTo("HELD");
        adminService.unblockListing(admin,listing);
        assertThatThrownBy(()->settlements.change(admin,payout,SettlementService.Action.RELEASE,null,"해제"))
                .isInstanceOf(BusinessException.class);
        workQueue.resolve(admin,order.getId(),new OperationsController.Reason("증빙 검토 완료"));
        settlements.change(admin,payout,SettlementService.Action.RELEASE,null,"검토 확인");
        assertThat(state("select status from settlements where id=?",payout)).isEqualTo("SCHEDULED");
    }

    @Test
    void suspendedSellerCanShipAndDeliveryDelayIsNotifiedOnce() {
        var order=draft(null);
        pay(order);
        adminService.suspendUser(admin,seller);
        shipping.register(seller,order.getId(),"kr.cjlogistics","1"+System.nanoTime());
        db.update("update shipments set created_at=now()-interval '11 days' where order_id=?",order.getId());
        var worker=new MarketplaceWorker(db,notifications,accounts);
        worker.notifyDeliveryDelay();
        worker.notifyDeliveryDelay();
        assertThat(workQueue.queue(WorkQueueController.WorkKind.DELIVERY_DELAY,0).data().counts().get("DELIVERY_DELAY")).isPositive();
        assertThat(db.queryForObject("select count(*) from notifications where reference_id=? and user_id=? and type='DELIVERY_DELAY'",
                Long.class,order.getId(),admin)).isOne();
        adminService.markShipmentDelivered(admin,order.getId(),null,"proof-1");
        workQueue.resolve(admin,order.getId(),new OperationsController.Reason("발송과 수령 증빙 확인 완료"));
        assertThat(state("select status from orders where id=?",order.getId())).isEqualTo("DELIVERED");
    }

    @Test
    void releasedDateAndKoreanPackNameAreAvailableToSearch() {
        assertThat(state("select released_at::text from optcg_release_dates where code='OP-01' and ? is not null",seller))
                .isEqualTo("2022-12-02");
        assertThat(db.queryForObject("select name_ko from catalog_set_names where code='OP-01'",String.class))
                .isEqualTo("로맨스 던");
    }

    @Autowired ItemRefundController itemRefunds;
    @Autowired PayoutBatchController batches;
    @Autowired BusinessSellerController business;
    @Autowired CommunityController community;
    @Autowired com.kant.cardhub.review.api.ReviewController reviews;

    @Test
    void regradingRetainsCostAndLeavesTradingEvidenceAlone() {
        var order=draft(null);
        confirm(order);
        var initial=collection.portfolio(buyer,null);
        var item=initial.holdings().getFirst().itemIds().getFirst();
        var change=new CollectionController.Correction(UUID.randomUUID(),item,"REGRADE","PSA","10","GEM MT");
        assertThatThrownBy(()->collection.correct(seller,change)).isInstanceOf(SecurityException.class);
        collection.correct(buyer,change);
        collection.correct(buyer,change);
        var graded=collection.portfolio(buyer,null);
        assertThat(graded.cost()).isEqualTo(initial.cost());
        assertThat(graded.holdings().getFirst().segment().grade()).isEqualTo("10");
        assertThat(state("select card_condition_snapshot from order_items where id=?",item)).isEqualTo("NEAR_MINT");
        collection.correct(buyer,new CollectionController.Correction(UUID.randomUUID(),item,"REMOVE",null,null,null));
        assertThat(collection.portfolio(buyer,null).quantity()).isZero();
        assertThat(state("select count(*) from public_trades where order_id=?",order.getId())).isEqualTo("1");
    }

    private void approveBusiness() {
        db.update("update listings set status='HIDDEN' where id=?",listing);
        var disclosure=new BusinessSellerController.Disclosure("Foil","대표","1234567890","제2027-서울-001",
                "서울시","0212345678","qa@example.org","서울시 반품처");
        var submitted=business.submit(seller,new BusinessSellerController.Application(disclosure,
                "01012345678","qa@example.org","cert-ref","identity-ref")).data();
        var check=new SellerService.Review(submitted.verificationId(),profile.accountId(),true,true,"QA");
        assertThatThrownBy(()->sellers.verify(admin,seller,check)).isInstanceOf(BusinessException.class);
        business.approve(admin,seller,new BusinessSellerController.Decision(check,true,true,true));
        assertThat(business.publicInfo(seller).data()).isEqualTo(disclosure);
        db.update("update listings set status='ACTIVE' where id=?",listing);
    }

    @Test
    void businessWithdrawalRightSurvivesConfirmationAndEvidenceIsPurgedOnlyAfterResolution() throws Exception {
        approveBusiness();
        var order=draft(null);
        confirm(order);
        db.update("update business_orders set withdraw_until=now()+interval '1 day' where order_id=?",order.getId());
        assertThat(withdrawals.request(buyer).status()).isEqualTo("PENDING");
        withdrawals.cancel(buyer);
        var ticket=support.create(buyer,new SupportService.Request(SupportService.Category.OTHER,null,null,null,"테스트"));
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        request.setContentType("image/png");
        request.setContent(png(2));
        UUID file=cases.upload(buyer,ticket,request).data();
        var worker=new PrivacyWorker(db,null);
        worker.purge(30);
        assertThat(cases.download(buyer,ticket,file,null).getBody()).isNotEmpty();
        db.update("update support_tickets set status='RESOLVED', resolved_at=now()-interval '40 days' where id=?",ticket);
        assertThat(worker.purge(0)).isZero();
        assertThat(cases.download(buyer,ticket,file,null).getBody()).isNotEmpty();
        worker.purge(30);
        assertThatThrownBy(()->cases.download(buyer,ticket,file,null)).isInstanceOf(BusinessException.class);
        assertThat(db.queryForObject("select content is null and purged_at is not null from support_evidence where id=?",
                Boolean.class,file)).isTrue();
    }

    @Test
    void returnAfterBusinessTransferRecordsRecoveryWithoutRewritingBankReceipt() {
        approveBusiness();
        var order=draft(null);
        var payout=confirm(order);
        db.update("update business_orders set withdraw_until=now()-interval '1 day' where order_id=?",order.getId());
        settlements.change(admin,payout,SettlementService.Action.CLAIM,null,null);
        var receipt=new SettlementService.Receipt("bank-"+payout,12500,profile.accountId());
        settlements.change(admin,payout,SettlementService.Action.PAY,receipt,null);
        var request=new ItemRefundController.Request(List.of(order.getItems().getFirst().getId()),
                SupportService.Category.FAKE,"위조 증빙",null);
        var ticket=itemRefunds.request(buyer,order.getId(),request).data().ticketId();
        cases.decide(admin,ticket,new CaseController.Decision(true,"승인"));
        cases.ship(buyer,ticket,new CaseController.Tracking("kr.cjlogistics","545"+System.nanoTime()));
        cases.receive(seller,ticket);
        itemRefunds.refund(admin,ticket,new OperationsController.Reason("반품 확인"));
        assertThat(itemRefunds.detail(ticket).data().get("recovery_due")).isEqualTo(12500L);
        assertThat(state("select payout_ref from settlements where id=?",payout)).isEqualTo(receipt.reference());
        assertThatThrownBy(()->accounts.withdraw(seller)).isInstanceOf(BusinessException.class);
        itemRefunds.recover(admin,ticket,new ItemRefundController.Recovery("credit-"+ticket,12500));
        assertThat(itemRefunds.detail(ticket).data().get("recovered_at")).isNotNull();
    }

    @Test
    void unconfirmedPartialRefundIsReconciledByLookupOnly() {
        approveBusiness();
        var order=orders.create(buyer,List.of(listing,anotherListing(seller)),"Seoul test address");
        pay(order);
        shipping.register(seller,order.getId(),"kr.cjlogistics","123"+System.nanoTime());
        adminService.markShipmentDelivered(admin,order.getId(),null,"delivery-proof");
        confirmation.confirm(buyer,order.getId());
        var item=db.queryForObject("select id from order_items where listing_id=?",UUID.class,listing);
        var ticket=itemRefunds.request(buyer,order.getId(),new ItemRefundController.Request(
                List.of(item),SupportService.Category.DAMAGED,"damage",null)).data().ticketId();
        cases.decide(admin,ticket,new CaseController.Decision(true,"반품 승인"));
        cases.ship(buyer,ticket,new CaseController.Tracking("kr.cjlogistics","400000000015"));
        cases.receive(seller,ticket);
        PaymentGateway pg=org.mockito.Mockito.mock(PaymentGateway.class);
        var service=new ItemRefundService(db,marketAudit,notifications,pg,tx);
        var request=tx.execute(status->service.prepare(admin,ticket,"확인"));
        db.update("update item_refunds set started_at=now()-interval '3 minutes' where ticket_id=?",ticket);
        assertThat(service.reconcileOne()).isTrue();
        assertThat(state("select state from item_refunds where ticket_id=?",ticket)).isEqualTo("UNKNOWN");
        assertThat(service.reconcileOne()).isFalse();
        service.notifyAdmins();
        service.notifyAdmins();
        assertThat(db.queryForObject("select count(*) from notifications where dedupe_key=?",Integer.class,
                "refund-alert:"+ticket+":UNKNOWN:"+admin)).isEqualTo(1);
        db.update("update item_refunds set next_lookup_at=now() where ticket_id=?",ticket);
        org.mockito.Mockito.when(pg.lookupItemRefund(request)).thenReturn(new PaymentGateway.ItemReceipt("receipt-"+ticket,Instant.now()));
        assertThat(service.reconcileOne()).isTrue();
        assertThat(state("select state from item_refunds where ticket_id=?",ticket)).isEqualTo("APPROVED");
        assertThat(service.reconcileOne()).isFalse();
        org.mockito.Mockito.verify(pg,org.mockito.Mockito.never()).cancelItems(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void soleTraderBundleReturnsOnlyTheSelectedItem() {
        approveBusiness();
        var other=anotherListing(seller);
        var order=orders.create(buyer,List.of(listing,other),"Seoul test address");
        pay(order);
        shipping.register(seller,order.getId(),"kr.cjlogistics","123"+System.nanoTime());
        adminService.markShipmentDelivered(admin,order.getId(),null,"delivery-proof");
        confirmation.confirm(buyer,order.getId());
        assertThat(business.snapshot(order.getId(),buyer).data().withdrawUntil()).isAfter(Instant.now());
        var payout=db.queryForObject("select id from settlements where order_id=?",UUID.class,order.getId());
        assertThatThrownBy(()->settlements.change(admin,payout,SettlementService.Action.CLAIM,null,null)).isInstanceOf(BusinessException.class);
        var item=db.queryForObject("select id from order_items where listing_id=?",UUID.class,other);
        var input=new ItemRefundController.Request(List.of(item),SupportService.Category.WITHDRAWAL,"반품",null);
        var created=itemRefunds.request(buyer,order.getId(),input).data();
        assertThat(created.estimate().amount()).isEqualTo(14000);
        var ticket=created.ticketId();
        var proof=new OperationsController.Reason("반품 확인");
        assertThatThrownBy(()->itemRefunds.refund(admin,ticket,proof)).isInstanceOf(BusinessException.class);
        cases.decide(admin,ticket,new CaseController.Decision(true,"반품 승인"));
        cases.ship(buyer,ticket,new CaseController.Tracking("kr.cjlogistics","400000000011"));
        cases.receive(seller,ticket);
        assertThat(itemRefunds.refund(admin,ticket,proof).data().state()).isEqualTo("APPROVED");
        assertThat(itemRefunds.refund(admin,ticket,proof).data().state()).isEqualTo("APPROVED");
        assertThat(itemRefunds.list(buyer,order.getId()).data().getFirst().get("item_ids")).isEqualTo(List.of(item));
        assertThat(state("select amount from settlements where id=?",payout)).isEqualTo("12500");
        assertThat(shop.mine(seller).data().revenue()).isEqualTo(10000L);
        assertThat(settlements.list(seller,0)).hasSize(1);
        assertThat(state("select count(*) from public_trades where order_id=?",order.getId())).isEqualTo("1");
        assertThat(collection.portfolio(buyer,null).quantity()).isEqualTo(1);
        assertThatThrownBy(()->itemRefunds.request(buyer,order.getId(),input)).isInstanceOf(BusinessException.class);
        var last=db.queryForObject("select id from order_items where listing_id=?",UUID.class,listing);
        var rest=itemRefunds.request(buyer,order.getId(),new ItemRefundController.Request(
                List.of(last),SupportService.Category.DAMAGED,"damage",null)).data();
        assertThat(rest.estimate().remaining()).isZero();
        assertThat(rest.estimate().returnPayer()).isEqualTo("SELLER");
        cases.decide(admin,rest.ticketId(),new CaseController.Decision(true,"반품 승인"));
        cases.ship(buyer,rest.ticketId(),new CaseController.Tracking("kr.cjlogistics","400000000012"));
        cases.receive(seller,rest.ticketId());
        itemRefunds.refund(admin,rest.ticketId(),proof);
        assertThat(state("select status from orders where id=?",order.getId())).isEqualTo("REFUNDED");
        assertThat(state("select amount from settlements where id=?",payout)).isEqualTo("0");
        assertThat(state("select count(*) from public_trades where order_id=?",order.getId())).isEqualTo("0");
    }

    @Test
    void batchPaymentPreservesAllocationsAndRecordsOneTransfer() {
        var first=draft(null);
        var a=confirm(first);
        listing=anotherListing(seller);
        var b=confirm(draft(null));
        var request=new PayoutBatchController.Request(UUID.randomUUID(),profile.accountId(),List.of(a,b));
        var claimed=batches.claim(admin,request).data();
        assertThat(claimed.amount()).isEqualTo(25800L);
        assertThatThrownBy(()->settlements.change(admin,a,SettlementService.Action.PAY,
            new SettlementService.Receipt("test-"+a,12500,profile.accountId()),null)).isInstanceOf(BusinessException.class);
        var receipt=new SettlementService.Receipt("bank-"+a,claimed.amount(),profile.accountId());
        assertThat(batches.pay(admin,claimed.id(),receipt).data().status()).isEqualTo("PAID");
        assertThat(batches.pay(admin,claimed.id(),receipt).data().status()).isEqualTo("PAID");
        assertThat(state("select count(*) from transfer_receipts where transfer_id=?",claimed.id())).isEqualTo("1");
    }

    @Test
    void reviewsHiddenOrRefundedAreExcludedFromEveryPublicTotal() {
        var order=draft(null);
        confirm(order);
        var written=reviews.create(buyer,order.getId(),
                new com.kant.cardhub.review.api.ReviewController.CreateReviewRequest(5,List.of(),"좋아요")).data();
        assertThat(shop.seller(seller).data().reviewerCount()).isOne();
        community.moderate(admin,written.id(),new CommunityController.Moderation(true,"신고"));
        assertThat(shop.seller(seller).data().reviewerCount()).isZero();
        community.moderate(admin,written.id(),new CommunityController.Moderation(false,"확인"));
        var refund=requests.adminRefund(admin,order.getId(),"환불");
        refunds.prepare(refund.getId());
        refunds.finalizeRefund(refund.getId(),1,PaymentGateway.PaymentGatewayResult.approved("CANCELED",Instant.now()));
        assertThat(shop.seller(seller).data().reviewCount()).isZero();
        assertThat(reviews.sellerReviews(seller,0,10).data().totalCount()).isZero();
        assertThat(reviews.mine(buyer,order.getId()).data().id()).isEqualTo(written.id());
    }

    @Test
    void agreedListingAcceptsBackupButNoSecondAgreement() {
        var first=offers.create(buyer,listing,8000);
        db.update("update offers set expires_at=now()+interval '1 hour' where id=?",first.id());
        var agreed=offers.respond(seller,first.id(),OfferDecision.ACCEPT,null);
        assertThat(agreed.expiresAt()).isAfter(Instant.now().plusSeconds(86390));
        var backup=offers.create(user("USER"),listing,9000);
        assertThatThrownBy(()->offers.respond(seller,backup.id(),OfferDecision.ACCEPT,null)).isInstanceOf(BusinessException.class);
        assertThat(listings.detail(listing).offerAgreed()).isTrue();
        assertThat(offers.mine(seller,com.kant.cardhub.offer.application.OfferRole.SELLER,0,20,null).items()).hasSize(2);
    }

    private Order draft(UUID offer) {
        return orders.createSingle(buyer,listing,offer,"Seoul test address");
    }

    private void pay(Order order) {
        var cmd = new PaymentCommand(buyer,order.getId(),"test-"+order.getId(),order.getOrderNo(),
                order.getTotalAmount(),"idem-"+order.getId());
        var attempt = preparation.prepare(cmd);
        var result = PaymentGateway.PaymentGatewayResult.approved("DONE",Instant.now());
        finalization.finalizeResult(attempt.paymentId(),result);
        assertThat(preparation.prepare(cmd).callGateway()).isFalse();
    }

    private String state(String sql, UUID id) {
        return db.queryForObject(sql, String.class,id);
    }

    @Test
    void quoteSurvivesCancellationAndIsConsumedOnceOnApproval() {
        var offer = offers.create(buyer,listing,8000);
        assertThat(listings.detail(listing,buyer).myOffer().id()).isEqualTo(offer.id());
        assertThat(listings.detail(listing).myOffer()).isNull();
        assertThat(listings.detail(listing,admin).myOffer()).isNull();
        var pending=offers.mine(buyer,com.kant.cardhub.offer.application.OfferRole.BUYER,
                0,20,com.kant.cardhub.offer.domain.OfferStatus.PENDING);
        assertThat(pending.items().getFirst().card().variantId()).isEqualTo(ANCHOR);
        var mine=listings.mine(seller,com.kant.cardhub.listing.domain.ListingEffectiveStatus.ACTIVE,
                "4/102","offers",0,1);
        assertThat(mine.items().getFirst().pendingOfferCount()).isOne();
        assertThat(mine.totalElements()).isOne();
        offers.respond(seller,offer.id(),OfferDecision.COUNTER,8500L);
        offers.respond(buyer,offer.id(),OfferDecision.ACCEPT,null);
        assertThat(db.queryForObject("""
            select message from notifications where reference_id=? and user_id=? and type='OFFER_REPLY'
            """,String.class,offer.id(),seller)).contains("역제안을 수락","8,500원").doesNotContain("주문해 주세요");
        assertThatThrownBy(() -> listings.hide(seller,listing)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> listings.update(seller,listing,CardCondition.NEAR_MINT,null,null,11000,3000,0L))
                .isInstanceOf(BusinessException.class);
        var first = draft(offer.id());
        assertThat(first.getTotalAmount()).isEqualTo(11500);
        orders.cancel(buyer,first.getId());
        assertThat(state("select status from offers where id=?",offer.id())).isEqualTo("ACCEPTED");
        long version = listings.detail(listing).version();
        assertThatThrownBy(() -> listings.update(seller,listing,CardCondition.NEAR_MINT,null,null,7000,3000,0L))
                .isInstanceOf(BusinessException.class);
        listings.update(seller,listing,CardCondition.NEAR_MINT,null,null,7000,3000,version);
        var next = draft(offer.id());
        assertThat(next.getTotalAmount()).isEqualTo(10000);
        pay(next);
        assertThat(state("select status from offers where id=?",offer.id())).isEqualTo("CONSUMED");
        assertThat(db.queryForObject("select count(*) from order_items where source_offer_id=?",Long.class,offer.id())).isOne();
    }

    private UUID confirm(Order order) {
        pay(order);
        tx.executeWithoutResult(unused -> {
            Order locked = repository.findByIdForUpdate(order.getId()).orElseThrow();
            locked.markShipped(seller,Instant.now());
            locked.markDelivered(Instant.now());
        });
        confirmation.confirm(buyer,order.getId());
        return db.queryForObject("select id from settlements where order_id=?",UUID.class,order.getId());
    }

    @Test
    void receiptIsIdempotentAndRefundAfterPaymentRequiresRecovery() {
        var order = draft(null);
        UUID id = confirm(order);
        var receipt = new SettlementService.Receipt("test-"+id,12500,profile.accountId());
        assertThatThrownBy(() -> settlements.change(admin,id,SettlementService.Action.PAY,receipt,null))
                .isInstanceOf(BusinessException.class);
        settlements.change(admin,id,SettlementService.Action.CLAIM,null,null);
        assertThatThrownBy(() -> settlements.change(buyer,id,SettlementService.Action.CLAIM,null,null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> settlements.change(buyer,id,SettlementService.Action.PAY,receipt,null))
                .isInstanceOf(BusinessException.class);
        settlements.change(admin,id,SettlementService.Action.PAY,receipt,null);
        settlements.change(admin,id,SettlementService.Action.PAY,receipt,null);
        assertThat(settlements.history(id)).hasSize(3);
        var refund = requests.adminRefund(admin,order.getId(),"오배송");
        refunds.prepare(refund.getId());
        var approved = PaymentGateway.PaymentGatewayResult.approved("CANCELED",Instant.now());
        refunds.finalizeRefund(refund.getId(),1,approved);
        assertThat(state("select status from settlements where id=?",id)).isEqualTo("RECOVERY_REQUIRED");
        assertThat(state("select status from listings where id=?",listing)).isEqualTo("HIDDEN");
        settlements.change(admin,id,SettlementService.Action.RECOVER,
                new SettlementService.Receipt("recovery-"+id,12500,profile.accountId()),null);
        assertThat(state("select status from settlements where id=?",id)).isEqualTo("RECOVERED");
    }

    @Test
    void timeoutReplaysReadOnlyAndManualLookupCanFinishAfterTheRetryLimit() {
        var order=draft(null);
        var cmd=new PaymentCommand(buyer,order.getId(),"unknown_"+order.getId(),order.getOrderNo(),
                order.getTotalAmount(),"idem-"+order.getId());
        var first=payments.confirm(cmd);
        assertThat(payments.confirm(cmd).status().name()).isEqualTo("UNKNOWN");
        assertThat(state("select confirm_attempt_count from payments where id=?",first.paymentId())).isEqualTo("1");
        db.update("update payments set manual_review_required=true,confirm_attempt_count=10 where id=?",first.paymentId());
        assertThat(payments.reconcile(first.paymentId()).status().name()).isEqualTo("UNKNOWN");
        db.update("update payments set manual_review_required=false,next_reconcile_at=now() where id=?",first.paymentId());
        assertThat(payments.reconcile(first.paymentId()).status().name()).isEqualTo("APPROVED");
        assertThat(state("select status from listings where id=?",listing)).isEqualTo("SOLD");
    }

    @Test
    void onlyIndependentReviewOfExpiredMissingPaymentCanReleaseReservation() {
        var order=draft(null);
        var cmd=new PaymentCommand(buyer,order.getId(),"unknown_"+order.getId(),order.getOrderNo(),
                order.getTotalAmount(),"idem-"+order.getId());
        UUID id=payments.confirm(cmd).paymentId();
        db.update("update payments set manual_review_required=true,confirm_attempt_count=10,provider_code='NOT_FOUND_PAYMENT' where id=?",id);
        assertThatThrownBy(()->finalization.confirmFailure(admin,id,10,"PG-100","미승인",PaymentGateway.Review.MISSING)).isInstanceOf(IllegalStateException.class);
        db.update("update orders set reservation_expires_at=now()-interval '1 hour' where id=?",order.getId());
        assertThatThrownBy(()->finalization.confirmFailure(seller,id,10,"PG-100","미승인",PaymentGateway.Review.MISSING)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(()->finalization.confirmFailure(admin,id,9,"PG-100","미승인",PaymentGateway.Review.MISSING)).isInstanceOf(IllegalStateException.class);
        assertThat(state("select status from listings where id=?",listing)).isEqualTo("RESERVED");
        finalization.confirmFailure(admin,id,10,"PG-100","미승인 확인",PaymentGateway.Review.MISSING);
        assertThat(state("select status from listings where id=?",listing)).isEqualTo("ACTIVE");
        assertThat(state("select status from payments where id=?",id)).isEqualTo("FAILED");
        assertThat(state("select action from admin_audit_logs where target_id=?",id)).isEqualTo("PAYMENT_FAILURE_VERIFIED");
    }

    @Test
    void staleWorkerOnlyResumesPreviouslyAuthorizedCancellations() {
        var order=draft(null);
        pay(order);
        var id=requests.request(buyer,order.getId(),"취소 요청").getId();
        var delay="update refunds set updated_at=now()-interval '10 minutes' where id=?";
        db.update(delay,id);
        assertThat(processor.findRecoverable(500)).doesNotContain(id);
        processor.recover(id);
        assertThat(state("select status from refunds where id=?",id)).isEqualTo("REQUESTED");
        requests.reject(admin,id,"재고 확인");
        requests.cancelSale(seller,order.getId(),"재고 없음");
        db.update(delay,id);
        assertThat(processor.findRecoverable(500)).contains(id);
        processor.recover(id);
        assertThat(state("select status from orders where id=?",order.getId())).isEqualTo("REFUNDED");
    }

    @Test
    void rejectionAndStaleResponseCannotCancelAnotherAttempt() {
        var order = draft(null);
        pay(order);
        var first = requests.request(buyer,order.getId(),"단순 취소");
        requests.reject(admin,first.getId(),"검토 필요");
        var second = requests.cancelSale(seller,order.getId(),"재고 없음");
        assertThat(refunds.prepare(second.getId()).attempt()).isEqualTo(2);
        var ok = PaymentGateway.PaymentGatewayResult.approved("CANCELED",Instant.now());
        assertThat(refunds.finalizeRefund(first.getId(),1,ok)).isEqualTo(RefundStatus.PROCESSING);
        assertThat(refunds.finalizeRefund(second.getId(),2,ok)).isEqualTo(RefundStatus.APPROVED);
        assertThat(state("select status from listings where id=?",listing)).isEqualTo("HIDDEN");
    }
    private static byte[] png(int color) throws Exception {
        var buffer = new java.io.ByteArrayOutputStream();
        var img = new java.awt.image.BufferedImage(32,32,java.awt.image.BufferedImage.TYPE_INT_RGB);
        img.setRGB(0,0,color);
        javax.imageio.ImageIO.write(img,"png",buffer);
        return buffer.toByteArray();
    }

    @Autowired com.kant.cardhub.storage.infrastructure.UploadSessionRepository sessions;
    @Test
    void staleUploadScanIncludesPendingAndUnattachedVerifiedPhotos() throws Exception {
        UUID verified=upload(51);
        UUID pending=uploads.presign(seller,"pending.png","image/png",png(1).length).uploadSessionId();
        tx.executeWithoutResult(status->{
            var due=sessions.lockExpiredPending(Instant.now().plusSeconds(90000),500);
            assertThat(due).extracting(s->s.getId()).contains(verified,pending);
        });
    }

    private UUID upload(int color) throws Exception {
        byte[] image=png(color);
        var target=uploads.presign(seller,"test.png","image/png",image.length);
        storage.put(target.storageKey(),"image/png",image);
        var result=uploads.complete(seller,target.uploadSessionId());
        assertThat(result.storageKey()).isNotEqualTo(target.storageKey());
        assertThat(uploads.complete(seller,target.uploadSessionId())).isEqualTo(result);
        return result.uploadSessionId();
    }

    @Test
    void declaredPrintingsUseSeparateMarketsAndVerifiedPhotos() throws Exception {
        var a=upload(1);
        var copy=upload(1);
        assertThatThrownBy(()->listings.create(seller,ANCHOR,CardLanguage.KO,CardCondition.NEAR_MINT,null,
                null,17000,0,List.of(a,copy))).isInstanceOf(BusinessException.class);
        var ko=listings.create(seller,ANCHOR,CardLanguage.KO,CardCondition.NEAR_MINT,null,
                null,17000,0,List.of(a,upload(2)));
        var card=catalog.cards(null,com.kant.cardhub.catalog.domain.GameCode.POKEMON,"4/102",null,null,true,
                null,null,"",0,20,null,CardLanguage.EN).items().getFirst();
        assertThat(card.editionVariantId()).isEqualTo(ANCHOR);
        assertThat(card.activeAsks()).anyMatch(ask->ask.language()==CardLanguage.KO && ask.variantId().equals(ko.cardVariantId()));
        assertThat(catalog.variantEditions(ANCHOR)).anyMatch(e->e.language()==CardLanguage.KO && e.sellerDeclared());
        assertThat(ko.images()).extracting(img->img.side().name()).containsExactly("FRONT","BACK");
        var cert=String.format("%09d",Math.floorMod(seller.hashCode(),1000000000));
        var psa=new Grading("PSA","10",null,cert);
        var another=UUID.randomUUID();
        com.kant.cardhub.SellerFixture.verified(db,buyer);
        db.update("""
            insert into listings(id,seller_id,card_variant_id,grading_company,grading_grade,grading_cert_number,
                price,shipping_fee,status,version,created_at,updated_at)
            select ?,?,card_variant_id,'PSA','10',?,1000,0,'ACTIVE',0,now(),now() from listings where id=?
            """,another,buyer,cert,listing);
        var ja=listings.create(seller,ANCHOR,CardLanguage.JA,null,psa,null,25000,0,List.of(upload(3),upload(4)));
        assertThat(List.of(ko.cardVariantId(),ja.cardVariantId(),ANCHOR)).doesNotHaveDuplicates();
        var more=List.of(upload(5),upload(6));
        assertThat(db.queryForObject("select count(*) from certificate_reviews where other_listing_id=?",
                Long.class,another)).isOne();
        var reason=new CaseController.ReviewReason("기존 보유 증빙 확인");
        assertThatThrownBy(()->cases.completeReview(buyer,ja.id(),another,reason)).isInstanceOf(BusinessException.class);
        cases.completeReview(admin,ja.id(),another,reason);
        assertThat(cases.certificateReviews(0).data()).noneMatch(row->another.equals(row.get("other_listing_id")));
        assertThatThrownBy(()->cases.completeReview(admin,ja.id(),another,reason)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->listings.create(seller,ANCHOR,CardLanguage.EN,null,psa,null,21000,0,more))
                .isInstanceOf(BusinessException.class);
        var second=listings.create(seller,ANCHOR,CardLanguage.JA,CardCondition.NEAR_MINT,null,null,3500,0,more);
        assertThat(second.cardVariantId()).isEqualTo(ja.cardVariantId());
        var alert=alerts.createForVariant(buyer,ja.cardVariantId(),10,"PSA:10:");
        assertThat(alert.getBaselinePrice()).isEqualTo(25000);
        var batch=segments.batch(List.of(ko.cardVariantId(),ja.cardVariantId()));
        assertThat(batch.get(ja.cardVariantId())).isEqualTo(segments.get(ja.cardVariantId()));
        assertThat(batch.get(ko.cardVariantId())).isEqualTo(segments.get(ko.cardVariantId()));
        assertThatThrownBy(()->segments.batch(java.util.Collections.nCopies(51,ANCHOR))).isInstanceOf(IllegalArgumentException.class);
        assertThat(alerts.evaluateVariant(ja.cardVariantId())).isZero();
        assertThat(shop.psa("pokemon",0,24).data().items()).extracting(ShopController.PsaCard::englishVariantId)
                .contains(ANCHOR);
        assertThat(shop.listings(seller,null,"","recent",0,24).data().items()).hasSize(4);
        assertThat(shop.mine(seller).data().profile().paused()).isFalse();
        shop.update(seller,new ShopController.Settings("상점",true,"휴가"));
        assertThat(shop.listings(seller,null,"","recent",0,24).data().items()).isEmpty();
        assertThatThrownBy(()->draft(null)).isInstanceOf(BusinessException.class);
        listings.update(seller,listing,CardCondition.NEAR_MINT,null,null,7500,3000,0L);
        assertThat(state("select previous_price from paused_listing_events where listing_id=?",listing)).isEqualTo("10000");
        shop.update(seller,new ShopController.Settings("상점",false,null));
        assertThat(state("select count(*) from paused_listing_events where listing_id=?",listing)).isEqualTo("0");
    }

    @Test
    void ordersAreReplayedForPortfolioAndDexAndFullRefundRollsBack() {
        Order order=draft(null);
        assertThat(collection.portfolio(buyer,null).quantity()).isZero();
        confirm(order);
        var detail=orderApi.detail(buyer,order.getId()).data();
        assertThat(detail.reviewed()).isFalse();
        assertThat(detail.itemCount()).isOne();
        assertThat(detail.sellerNickname()).isNotBlank();
        assertThat(detail.firstItemName()).isEqualTo(detail.items().getFirst().listingTitle());
        assertThat(detail.items().getFirst().card().variantId()).isEqualTo(ANCHOR);
        assertThat(market.recentTrades(ANCHOR,100,"NEAR_MINT",null,null,null).data())
                .extracting(t->t.listingId()).contains(listing);
        assertThat(market.recentTrades(ANCHOR,100,null,"PSA","10",null).data())
                .extracting(t->t.listingId()).doesNotContain(listing);
        assertThat(collection.portfolio(buyer,null).quantity()).isOne();
        assertThat(collection.portfolio(buyer,null).cost()).isEqualTo(10000);
        assertThat(collection.portfolio(buyer,null).pricedCost()).isEqualTo(10000);
        assertThat(collection.portfolio(seller,null).sales().getFirst().card().setId()).isNotNull();
        assertThat(collection.portfolio(seller,null).salesWithoutCost()).isOne();
        assertThat(collection.history(buyer,null,7)).hasSize(7);
        assertThat(collection.dex(buyer,null,null,true,0,20).owned()).isOne();
        var refund=requests.adminRefund(admin,order.getId(),"전액 환불");
        assertThat(collection.portfolio(buyer,null).quantity()).isOne();
        refunds.prepare(refund.getId());
        refunds.finalizeRefund(refund.getId(),1,PaymentGateway.PaymentGatewayResult.approved("CANCELED",Instant.now()));
        assertThat(collection.portfolio(buyer,null).quantity()).isZero();
        assertThat(collection.portfolio(seller,null).sales()).isEmpty();
        assertThat(collection.dex(buyer,null,null,true,0,20).owned()).isZero();
    }

    @Test
    void savedAddressesArePrivateAndHaveOneDefault() {
        var address=new ShippingAddressRequest("구매자","01000000000","01234","서울","101호","문 앞");
        UUID first=addresses.create(buyer,new AddressController.Input("집",address,false)).data();
        UUID other=addresses.create(buyer,new AddressController.Input("직장",address,true)).data();
        assertThat(state("select address_ciphertext from saved_addresses where id=?",first)).doesNotContain("서울","문 앞");
        assertThat(addresses.list(seller).data()).isEmpty();
        assertThatThrownBy(()->addresses.makeDefault(seller,first)).isInstanceOf(BusinessException.class);
        assertThat(addresses.list(buyer).data()).filteredOn(AddressController.Saved::isDefault)
                .extracting(AddressController.Saved::id).containsExactly(other);
        addresses.delete(buyer,other);
        assertThat(addresses.list(buyer).data().getFirst().isDefault()).isTrue();
    }

    @Test
    void sharedTrackingRequiresTheSameSellerBuyerAndDestination() {
        String tracking="1"+System.nanoTime();
        var first=draft(null);
        pay(first);
        shipping.register(seller,first.getId(),"kr.cjlogistics",tracking);
        for (String address:List.of("Seoul test address","Different address")) {
            UUID item=UUID.randomUUID();
            db.update("""
                insert into listings(id,seller_id,card_variant_id,card_condition,price,shipping_fee,status,version,created_at,updated_at)
                values(?,?,?,'NEAR_MINT',10000,3000,'ACTIVE',0,now(),now())
                """,item,seller,ANCHOR);
            var next=orders.createSingle(buyer,item,null,address);
            pay(next);
            if (address.startsWith("Seoul")) {
                assertThat(shipping.register(seller,next.getId(),"kr.cjlogistics",tracking).getTrackingNumber())
                        .isEqualTo(tracking);
            } else {
                assertThatThrownBy(()->shipping.register(seller,next.getId(),"kr.cjlogistics",tracking))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(state("select status from orders where id=?",next.getId())).isEqualTo("PAID");
            }
        }
    }

    @Test
    void repeatedUncertainRefundNeedsManualReviewWithoutChangingItsIdempotencyKey() {
        var order=draft(null);
        pay(order);
        var id=requests.cancelSale(seller,order.getId(),"재고 부족").getId();
        for (int i=0;i<10;i++) {
            assertThat(refunds.prepare(id).attempt()).isOne();
            refunds.finalizeRefund(id,1,PaymentGateway.PaymentGatewayResult.unknown("TIMEOUT"));
        }
        db.update("update refunds set updated_at=now()-interval '1 hour' where id=?",id);
        assertThat(processor.findRecoverable(500)).doesNotContain(id);
        processor.recover(id);
        assertThat(state("select status from refunds where id=?",id)).isEqualTo("UNKNOWN");
        assertThat(processor.approve(id)).isEqualTo(RefundStatus.APPROVED);
        assertThat(state("select status from orders where id=?",order.getId())).isEqualTo("REFUNDED");
    }

    @Test
    void canceledReturnDoesNotReleaseThePayoutOrReuseAnOldNotice() throws Exception {
        var order=draft(null);
        pay(order);
        var parcel=shipping.register(seller,order.getId(),"kr.cjlogistics","1"+System.nanoTime());
        tx.executeWithoutResult(ignored->repository.findByIdForUpdate(order.getId()).orElseThrow().markDelivered(Instant.now()));
        db.update("""
            update shipments set status='DELIVERED',delivered_at=now()-interval '8 days',
                auto_confirm_notice_sent_at=now()-interval '2 days' where id=?
            """,parcel.getId());
        UUID ticket=support.create(buyer,new SupportService.Request(SupportService.Category.DAMAGED,
                order.getId(),null,null,"파손"));
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        request.setContentType("image/png");
        request.setContent(png(1));
        var file=cases.upload(buyer,ticket,request).data();
        cases.request(buyer,order.getId(),new CaseController.ReturnRequest(ticket,"파손"));
        cases.decide(admin,ticket,new CaseController.Decision(true,"반송 필요"));
        cases.cancelReturn(admin,ticket,new CaseController.Intervention("양측 합의",file));
        support.resolve(admin,ticket,"거래 진행");
        assertThat(automatic.findAutoConfirmDue(100)).doesNotContain(parcel.getId());
        assertThat(automatic.sendNotice(parcel.getId())).isTrue();
        assertThat(automatic.autoConfirm(parcel.getId())).isEmpty();
        confirmation.confirm(buyer,order.getId());
        assertThat(state("select status from settlements where order_id=?",order.getId())).isEqualTo("HELD");
    }

    @Autowired com.kant.cardhub.shipment.application.ShipmentApplicationService shipping;
    @Autowired com.kant.cardhub.shipment.application.ShipmentAutoConfirmationService automatic;

    @Test
    void evidenceIsPrivateAndNeitherReturnNorUncertainTransferCanBeBypassed() throws Exception {
        var order=draft(null);
        UUID id=confirm(order);
        settlements.change(admin,id,SettlementService.Action.CLAIM,null,null);
        UUID ticket=support.create(buyer,new SupportService.Request(SupportService.Category.DAMAGED,
                order.getId(),null,null,"파손"));
        assertThat(db.queryForObject("select count(*) from public_trades where order_id=?",Integer.class,order.getId())).isZero();
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        request.setContentType("image/png");
        request.setContent(png(1));
        var file=cases.upload(buyer,ticket,request).data();
        assertThat(cases.download(buyer,ticket,file,null).getBody()).isNotEmpty();
        assertThat(cases.thread(seller,ticket).data().evidence()).isEmpty();
        assertThatThrownBy(()->cases.download(seller,ticket,file,null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->cases.download(admin,ticket,file,null)).isInstanceOf(BusinessException.class);
        assertThat(cases.download(admin,ticket,file,"분쟁 검토").getBody()).isNotEmpty();
        assertThatThrownBy(()->cases.download(UUID.randomUUID(),ticket,file,null)).isInstanceOf(BusinessException.class);
        cases.request(buyer,order.getId(),new CaseController.ReturnRequest(ticket,"파손"));
        cases.decide(admin,ticket,new CaseController.Decision(true,"반송 필요"));
        assertThatThrownBy(()->requests.adminRefund(admin,order.getId(),"반품중")).isInstanceOf(BusinessException.class);
        settlements.change(admin,id,SettlementService.Action.CANCEL_CLAIM,null,"은행 미송금 확인");
        assertThatThrownBy(()->requests.adminRefund(admin,order.getId(),"반품중")).isInstanceOf(BusinessException.class);
        db.update("update order_returns set approved_at=now()-interval '73 hours' where ticket_id=?",ticket);
        var worker=new MarketplaceWorker(db,notifications,accounts);
        tx.executeWithoutResult(ignored -> {worker.notifyLateReturns();worker.notifyLateReturns();});
        assertThat(db.queryForObject("select count(*) from notifications where reference_id=? and dedupe_key like 'return-late:%'",
                Long.class,ticket)).isEqualTo(2);
        assertThat(state("select status from order_returns where ticket_id=?",ticket)).isEqualTo("APPROVED");
        cases.ship(buyer,ticket,new CaseController.Tracking("kr.cjlogistics","100000000001"));
        var issue=new CaseController.Intervention("다른 카드가 반송됨",file);
        assertThatThrownBy(()->cases.cancelReturn(seller,ticket,issue)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->cases.disputeReturn(admin,ticket,new CaseController.Intervention("증빙 없음",UUID.randomUUID())))
                .isInstanceOf(BusinessException.class);
        cases.disputeReturn(admin,ticket,issue);
        cases.reply(seller,ticket,new OperationsController.Reply("반송 검토 요청"));
        assertThat(cases.thread(buyer,ticket).data().messages().getFirst().get("actor_role")).isEqualTo("SELLER");
        assertThat(cases.thread(buyer,ticket).data().orderNo()).isEqualTo(order.getOrderNo());
        assertThat(orderApi.detail(seller,order.getId()).data().returnStatus()).isEqualTo("DISPUTED");
        assertThat(orderApi.purchases(buyer,0,20).data().getFirst().openTicketId()).isEqualTo(ticket);
        assertThatThrownBy(()->requests.adminRefund(admin,order.getId(),"검토 중")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->support.resolve(admin,ticket,"종결")).isInstanceOf(BusinessException.class);
        cases.correctTracking(admin,ticket,new CaseController.Correction(
                new CaseController.Tracking("kr.cjlogistics","100000000002"),"운송장 재확인",file));
        assertThat(state("select tracking_number from order_returns where ticket_id=?",ticket)).isEqualTo("100000000002");
        assertThatThrownBy(()->cases.receive(buyer,ticket)).isInstanceOf(BusinessException.class);
        cases.receive(seller,ticket);
        var refund=requests.adminRefund(admin,order.getId(),"반품 완료");
        refunds.prepare(refund.getId());
        refunds.finalizeRefund(refund.getId(),1,PaymentGateway.PaymentGatewayResult.approved("CANCELED",Instant.now()));
        support.resolve(admin,ticket,"전액 환불 완료");
        assertThat(state("select status from settlements where id=?",id)).isEqualTo("REVERSED");
    }
    @Test
    void targetPriceFiresOnceWhenFirstMatchingListingAppears() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            db.update("update listings set status='HIDDEN' where card_variant_id=? and status='ACTIVE'",ANCHOR);
            var alarm=alerts.absolute(buyer,ANCHOR,"NEAR_MINT",10000L);
            assertThat(alarm.isActive()).isTrue();
            assertThat(alerts.evaluateVariant(ANCHOR)).isZero();
            db.update("update listings set status='ACTIVE',card_condition='MINT' where id=?",listing);
            assertThat(alerts.evaluateVariant(ANCHOR)).isZero();
            db.update("update listings set card_condition='NEAR_MINT' where id=?",listing);
            assertThat(alerts.evaluateVariant(ANCHOR)).isOne();
            assertThat(alerts.evaluateVariant(ANCHOR)).isZero();
            assertThat(alarm.getTriggeredPrice()).isEqualTo(10000L);
        });
    }

    @Test
    void verifiedPricesStayInTheirEditionAndNeverBecomeSales() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var today=java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
            var before=market.market(ANCHOR,null,null,null,null).data().segments();
            var input=new VerifiedPrices.Input(null,"PSA","10",null,new java.math.BigDecimal("57000"),
                    "KRW","Verified sale",today.minusDays(8),null);
            UUID ko=verified.save(admin,ANCHOR,CardLanguage.KO,input);
            assertThat(ko).isNotEqualTo(ANCHOR);
            var entries=verified.review(ANCHOR,CardLanguage.KO).entries();
            assertThat(entries).hasSize(1);
            assertThat(verified.list(0,100,true).items()).anyMatch(row->row.variantId().equals(ko)
                    && row.stale() && row.price().id().equals(entries.getFirst().id()));
            assertThat(market.priceGuide(ANCHOR).data().segments()).isEmpty();
            assertThat(market.priceGuide(ko).data().segments()).singleElement().satisfies(g->{
                assertThat(g.key()).isEqualTo(new PriceGuide.Key(null,"PSA","10",null));
                assertThat(g.quotes()).singleElement().satisfies(q->{
                    assertThat(q.krwReference()).isEqualByComparingTo("57000");
                    assertThat(q.sourceName()).isEqualTo("Verified sale");
                    assertThat(q.stale()).isTrue();
                });
            });
            verified.save(admin,ko,CardLanguage.KO,new VerifiedPrices.Input(null,"PSA","10",null,
                    new java.math.BigDecimal("15.60"),"USD","Market",today,entries.getFirst().id()));
            var corrected=verified.review(ko,CardLanguage.KO).entries().getFirst();
            assertThat(corrected.amount()).isEqualByComparingTo("15.60");
            verified.remove(admin,ko,corrected.id());
            assertThat(market.priceGuide(ko).data().segments()).isEmpty();
            assertThat(db.queryForObject("select count(*) from verified_reference_prices where variant_id=? and retired_at is not null",Integer.class,ko)).isEqualTo(2);
            assertThat(db.queryForObject("select count(*) from admin_audit_logs where target_id=? and action like 'PRICE_%'",Integer.class,ko)).isEqualTo(3);
            assertThat(market.market(ANCHOR,null,null,null,null).data().segments()).isEqualTo(before);
        });
    }

    @Test
    void mappingMatchesProductLanguageGameAndOnlyExplicitGrades() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            mappings.link(admin,ANCHOR,"test_product","대조 완료");
            var target=mappings.next().orElseThrow();
            assertThat(target.variant()).isEqualTo(ANCHOR);
            var source="""
                {"data":{"id":"test_product","language":"en","game":"pokemon","gradedPrices":[
                {"grader":"raw","grade":"ungraded","currency":"USD","price":1.23,"updatedAt":"2026-10-05T09:20:50Z"},
                {"grader":"any","grade":"10","currency":"USD","price":4,"updatedAt":"2026-10-05T09:20:50Z"},
                {"grader":"any","grade":"9","currency":"USD","price":3,"updatedAt":"2026-10-05T09:20:50Z"},
                {"grader":"bgs","grade":"10","label":"Black","currency":"USD","price":60,"updatedAt":"2026-10-05T09:20:50Z"},
                {"grader":"psa","grade":"10","currency":"USD","price":29.5,"updatedAt":"2026-10-05T09:20:50Z"}]}}
                """;
            mappings.apply(target,json.readTree(source));
            assertThat(references.get(ANCHOR)).filteredOn(p->p.provider().equals("TCGGRAPH"))
                    .singleElement().satisfies(p->assertThat(p.amount()).isEqualByComparingTo("1.23"));
            assertThat(references.get(ANCHOR,"PSA:10:")).singleElement()
                    .satisfies(p->assertThat(p.amount()).isEqualByComparingTo("29.5"));
            assertThat(references.get(ANCHOR,"PSA:9:")).isEmpty();
            assertThat(references.get(ANCHOR,"BGS:10:")).isEmpty();
            assertThat(references.get(ANCHOR,"BGS:10:Black")).hasSize(1);
            mappings.failed(target);
            assertThat(market.priceGuide(ANCHOR).data().gradedStatus()).isEqualTo(PriceGuide.Status.FAILED);
            assertThat(references.get(ANCHOR,"PSA:10:")).hasSize(1);
            mappings.apply(target,json.readTree(source.replace("\"en\"","\"ja\"")));
            assertThat(references.get(ANCHOR,"PSA:10:")).isEmpty();
            assertThat(mappings.links(0).getFirst().lastError()).isEqualTo("IDENTITY_MISMATCH");
        });
    }

    @Test
    void payoutNeedsEveryCompletedDayAfterPayment() {
        var order=draft(null);
        confirm(order);
        assertThatThrownBy(()->settlements.requireSynced(order.getId())).isInstanceOf(BusinessException.class);
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            db.update("update payments set approved_at=now()-interval '2 days' where order_id=?",order.getId());
            var yesterday=java.time.LocalDate.now(ReconciliationService.SEOUL).minusDays(1);
            String add="insert into reconciliation_days(day,checked_at,transaction_count) values(?,now(),0) on conflict do nothing";
            db.update(add,yesterday.minusDays(1));
            db.update("delete from reconciliation_days where day=?",yesterday);
            assertThatThrownBy(()->settlements.requireSynced(order.getId())).isInstanceOf(BusinessException.class);
            db.update(add,yesterday);
            settlements.requireSynced(order.getId());
        });
    }

    @Test
    void reconciliationRetainsHoldsAndDoesNotReportMissingDaysAsSynced() {
        var order=draft(null);
        var payout=confirm(order);
        var at=java.time.OffsetDateTime.parse("2025-02-01T00:15:30+09:00");
        var day=at.toLocalDate();
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            db.update("update payments set approved_at=? where order_id=?",at,order.getId());
            assertThat(reconciliation.report(day).synced()).isFalse();
            var event=new ReconciliationService.Event("sample",order.getOrderNo(),"KRW",13000,"DONE",at);
            assertThat(reconciliation.replace(day,List.of(event),admin).differences()).isEmpty();
            var cancel=new ReconciliationService.Event("cancel",order.getOrderNo(),"KRW",-13000,"CANCELED",at.plusMinutes(1));
            assertThat(reconciliation.replace(day,List.of(event,cancel),admin).differences())
                    .extracting(ReconciliationService.Difference::event).containsExactly("CANCELED");
            assertThat(state("select status from settlements where id=?",payout)).isEqualTo("HELD");
            assertThatThrownBy(()->settlements.change(admin,payout,SettlementService.Action.RELEASE,null,"확인"))
                    .isInstanceOf(BusinessException.class);
            assertThat(reconciliation.replace(day,List.of(event),admin).differences()).isEmpty();
            assertThat(state("select status from settlements where id=?",payout)).isEqualTo("HELD");
        });
    }

    @Test
    void rejectedSellerMustResubmitWithFreshReview() {
        var id=user("USER");
        var application=new SellerService.Application("INDIVIDUAL","01000001234","sample@example.test");
        sellers.apply(id,application);
        var old=sellers.account(id,new SellerService.Account("테스트은행","1234567890","테스트"));
        var rejection=new SellerService.Reject(old.verificationId(),old.accountId(),"보완 필요");
        assertThat(sellers.reject(admin,id,rejection).status()).isEqualTo("REJECTED");
        assertThatThrownBy(()->sellers.requireReady(id)).isInstanceOf(BusinessException.class);
        var next=sellers.apply(id,application);
        assertThat(next.verificationId()).isNotEqualTo(old.verificationId());
        assertThatThrownBy(()->sellers.reject(admin,id,rejection)).isInstanceOf(BusinessException.class);
        assertThat(sellers.profile(id).ready()).isFalse();
    }
    @Test
    void adminSearchAndInvalidListingRequests() throws Exception {
        var o=draft(null);
        for (var kind:OperationsSearch.Kind.values()) search.find(kind,"","",0);
        assertThat(search.find(OperationsSearch.Kind.ORDER,o.getOrderNo(),"",0).data())
                .extracting(OperationsSearch.Item::id).containsExactly(o.getId());
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(web)
                .apply(springSecurity()).build();
        var member=org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                .user(seller.toString()).roles("USER");
        for (String path: List.of("search?kind=USER","external-printings","reconciliation?day=2026-11-01"))
            mvc.perform(get("/api/v1/admin/"+path).with(member)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/sellers/"+seller)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/users/me/addresses")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/listings").with(member).contentType("application/json").content("""
                {"cardVariantId":"%s","language":"JA","cardCondition":"MINT","price":5000,
                 "photos":[{"side":"FRONT","uploadSessionId":"%s"},{"side":"FRONT","uploadSessionId":"%s"}]}
                """.formatted(ANCHOR,UUID.randomUUID(),UUID.randomUUID()))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/listings").with(member).contentType("application/json").content("""
                {"cardVariantId":"%s","cardCondition":"MINT","price":5000,"uploadSessionIds":["%s","%s"]}
                """.formatted(ANCHOR,UUID.randomUUID(),UUID.randomUUID()))).andExpect(status().isBadRequest());
    }
    @Test
    void concurrentPayoutClaimsHaveExactlyOneOwner() throws Exception {
        var order=draft(null);
        UUID payout=confirm(order);
        var actors=List.of(admin,user("ADMIN"));
        var gate=new java.util.concurrent.CyclicBarrier(2);
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var jobs=actors.stream().map(actor -> pool.submit(()->{
                gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                try {
                    settlements.change(actor,payout,SettlementService.Action.CLAIM,null,null);
                    return true;
                } catch (BusinessException denied) { return false; }
            })).toList();
            int winners=0;
            for (var job:jobs) if (job.get(10,java.util.concurrent.TimeUnit.SECONDS)) winners++;
            assertThat(winners).isOne();
        }
        assertThat(settlements.history(payout)).filteredOn(e->"CLAIM".equals(e.get("action"))).hasSize(1);
    }
}
