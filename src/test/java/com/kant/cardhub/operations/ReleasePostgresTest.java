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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=${TEST_DB_URL}",
        "spring.datasource.username=${TEST_DB_USERNAME}",
        "spring.datasource.password=${TEST_DB_PASSWORD}",
        "cardhub.fee-waived=false", "cardhub.worker.enabled=false"
})
@ActiveProfiles("postgres-test")
@EnabledIfEnvironmentVariable(named="TEST_DB_URL", matches="jdbc:postgresql://(localhost|127[.]0[.]0[.]1):[0-9]+/[a-z_]+_test")
class ReleasePostgresTest {
    @Autowired JdbcTemplate db;
    @Autowired SellerService sellers;
    @Autowired OfferService offers;
    @Autowired ListingService listings;
    @Autowired OrderApplicationService orders;
    @Autowired OrderConfirmationService confirmation;
    @Autowired OrderRepository repository;
    @Autowired PaymentPreparationService preparation;
    @Autowired PaymentFinalizationService finalization;
    @Autowired RefundRequestService requests;
    @Autowired RefundTransactionService refunds;
    @Autowired SettlementService settlements;
    @Autowired TransactionTemplate tx;
    @Autowired SupportService support;
    @Autowired com.kant.cardhub.user.application.UserService accounts;
    @Autowired com.kant.cardhub.notification.application.NotificationService notifications;

    @Test
    void lateShippingNotifiesEachPartyOnceAndPreventsWithdrawalDuringSale() {
        Order order = draft(null);
        pay(order);
        assertThatThrownBy(() -> accounts.withdraw(seller)).isInstanceOf(BusinessException.class);
        db.update("update orders set ship_by=now()-interval '1 hour' where id=?",order.getId());
        var worker = new MarketplaceWorker(db,notifications,accounts);
        tx.executeWithoutResult(ignored -> {
            worker.notifyOverdue();
            worker.notifyOverdue();
        });
        assertThat(db.queryForObject("""
            select count(*) from notifications where reference_id=? and type='SHIPMENT_OVERDUE'
            """,Long.class,order.getId())).isEqualTo(2);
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
        mvc.perform(get("/api/v1/users/me/seller").with(member)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lastFour").value("7890"))
                .andExpect(jsonPath("$.data.number").doesNotExist())
                .andExpect(jsonPath("$.data.phone").doesNotExist());
        for (String path : java.util.List.of("sellers","settlements","audit-logs","support")) {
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
        assertThat(support.list(seller,0)).isEmpty();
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
        var evidence = sellers.inspect(admin,seller,"본인 확인");
        assertThat(evidence.number()).isEqualTo("1234567890");
        assertThat(db.queryForObject("select account_ciphertext from payout_accounts where seller_id=?",String.class,seller))
                .doesNotContain("1234567890");
        var review = new SellerService.Review(profile.verificationId(),profile.accountId(),true,true,"QA-TEST");
        assertThatThrownBy(() -> sellers.verify(seller,seller,review)).isInstanceOf(BusinessException.class);
        assertThat(sellers.verify(admin,seller,review).ready()).isTrue();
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
        offers.respond(seller,offer.id(),OfferDecision.COUNTER,8500L);
        offers.respond(buyer,offer.id(),OfferDecision.ACCEPT,null);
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
        settlements.change(admin,id,SettlementService.Action.PAY,receipt,null);
        settlements.change(admin,id,SettlementService.Action.PAY,receipt,null);
        assertThat(settlements.history(id)).hasSize(2);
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
}
