package com.kant.cardhub.payment.infrastructure;

import com.kant.cardhub.payment.application.port.PaymentGateway;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.client.RestClient;
import static org.assertj.core.api.Assertions.assertThat;

/** Requires a fresh authorization for a disposable test order. Never read production credentials. */
@EnabledIfEnvironmentVariable(named="CARDHUB_RUN_TOSS_SANDBOX",matches="true")
class TossSandboxTest {
    @Test
    void confirmLookupAndCancelTestOrder() {
        String secret=required("TOSS_TEST_SECRET_KEY"), key=required("TOSS_TEST_PAYMENT_KEY");
        if (!secret.startsWith("test_")) throw new IllegalArgumentException("테스트 키만 허용합니다.");
        String order=required("TOSS_TEST_ORDER_ID");
        long amount=Long.parseLong(required("TOSS_TEST_AMOUNT"));
        var gateway=new TossPaymentGateway(RestClient.builder(),new TossPaymentProperties(
                "toss","https://api.tosspayments.com",secret,Duration.ofSeconds(5),Duration.ofSeconds(30)),Clock.systemUTC());
        var charge=new PaymentGateway.ConfirmRequest(key,order,amount,UUID.randomUUID().toString());
        boolean partial=Boolean.parseBoolean(System.getenv("TOSS_TEST_PARTIAL_REFUND"));
        if(partial) {
            assertThat(amount).isGreaterThan(1);
            assertThat(gateway.supportsItemRefund(key,order,amount)).isTrue();
        }
        var result=gateway.confirm(charge);
        assertThat(result.status()).isEqualTo(PaymentGateway.ResultStatus.APPROVED);
        var snapshot=gateway.lookup(key);
        assertThat(snapshot.status()).isEqualTo(PaymentGateway.ResultStatus.APPROVED);
        assertThat(key.equals(snapshot.paymentKey()) && order.equals(snapshot.orderId()) && Long.valueOf(amount).equals(snapshot.totalAmount())).isTrue();
        if(partial) {
            var first=new PaymentGateway.ItemCancel(key,order,amount,amount/2,amount-amount/2,UUID.randomUUID().toString());
            var receipt=gateway.cancelItems(first);
            assertThat(receipt).isNotNull();
            assertThat(gateway.cancelItems(first)).isEqualTo(receipt);
            assertThat(gateway.cancelItems(new PaymentGateway.ItemCancel(key,order,amount,first.remaining(),0,
                    UUID.randomUUID().toString()))).isNotNull();
        } else {
            var cancel=new PaymentGateway.CancelRequest(key,order,amount,"통합 테스트",UUID.randomUUID().toString());
            assertThat(gateway.cancel(cancel).status()).isEqualTo(PaymentGateway.ResultStatus.APPROVED);
        }
        assertThat(gateway.lookup(key).providerStatus()).isEqualTo("CANCELED");
    }

    private String required(String name) {
        var value=System.getenv(name);
        if (value==null || value.isBlank()) throw new IllegalArgumentException(name+" is required");
        return value;
    }
}
