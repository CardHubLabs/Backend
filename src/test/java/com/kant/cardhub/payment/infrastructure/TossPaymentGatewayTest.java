package com.kant.cardhub.payment.infrastructure;

import com.kant.cardhub.payment.application.port.PaymentGateway;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class TossPaymentGatewayTest {
    @Test
    void independentReviewRequiresDefinitiveProviderEvidence() {
        var full=new TossPaymentGateway.TossPaymentResponse("k","o",1000L,"CARD",null,"DONE","2026-12-01",1000L);
        var partial=new TossPaymentGateway.TossPaymentResponse("k","o",1000L,"CARD",null,"PARTIAL_CANCELED",null,500L);
        var canceled=new TossPaymentGateway.TossPaymentResponse("k","o",1000L,"CARD",null,"CANCELED",null,0L);
        assertThat(TossPaymentGateway.classifyReview("k","o",1000,full)).isEqualTo(PaymentGateway.Review.FULL_BALANCE);
        assertThat(TossPaymentGateway.classifyReview("k","o",500,full)).isEqualTo(PaymentGateway.Review.UNRESOLVED);
        assertThat(TossPaymentGateway.classifyReview("k","o",1000,partial)).isEqualTo(PaymentGateway.Review.UNRESOLVED);
        assertThat(TossPaymentGateway.classifyReview("k","o",1000,canceled)).isEqualTo(PaymentGateway.Review.FULLY_CANCELED);
        assertThat(TossPaymentGateway.classifyReview("x","o",1000,canceled)).isEqualTo(PaymentGateway.Review.UNRESOLVED);
    }

    private final TossPaymentGateway gateway = new TossPaymentGateway(
                RestClient.builder(),
                new TossPaymentProperties(
                        "toss", "https://api.tosspayments.test", "test_secret",
                        Duration.ofSeconds(1), Duration.ofSeconds(1)
                ),
                Clock.fixed(Instant.parse("2026-08-25T00:00:00Z"), ZoneOffset.UTC)
        );

    @Test
    void partialRefundChecksIdentityAndRecoversTheSameReceiptAfterLostResponse() throws Exception {
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        String template="""
            {"paymentKey":"key","orderId":"order","totalAmount":3000,"status":"%s","balanceAmount":%d,
             "isPartialCancelable":%s,"cancels":%s}
            """;
        var body=new java.util.concurrent.atomic.AtomicReference<>(template.formatted("IN_PROGRESS",3000,false,"[]"));
        var posts=new java.util.concurrent.atomic.AtomicInteger();
        var sent=new java.util.concurrent.atomic.AtomicReference<String>();
        String partial=template.formatted("PARTIAL_CANCELED",1800,true,"""
            [{"transactionKey":"tx-1","cancelAmount":1200,"cancelStatus":"DONE",
              "cancelReason":"Foil return test","canceledAt":"2026-12-23T15:30:00+09:00"}]
            """);
        server.createContext("/v1/payments/key",exchange->{
            boolean post="POST".equals(exchange.getRequestMethod());
            if(post) {
                posts.incrementAndGet();
                sent.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                body.set(partial);
            }
            var bytes=(post?"{}":body.get()).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type","application/json");
            exchange.sendResponseHeaders(post?503:200,bytes.length);
            try(var out=exchange.getResponseBody()){out.write(bytes);}
        });
        server.start();
        try {
            var http=new TossPaymentGateway(RestClient.builder(),new TossPaymentProperties("toss",
                    "http://127.0.0.1:"+server.getAddress().getPort(),"test_secret",Duration.ofSeconds(3),
                    Duration.ofSeconds(3)),Clock.systemUTC());
            assertThat(http.supportsItemRefund("key","order",3000)).isFalse();
            body.set(template.formatted("IN_PROGRESS",3000,true,"[]"));
            assertThat(http.supportsItemRefund("key","order",3000)).isTrue();
            assertThat(http.supportsItemRefund("key","different",3000)).isFalse();
            var request=new PaymentGateway.ItemCancel("key","order",3000,1200,1800,"test");
            body.set(template.formatted("DONE",3000,false,"[]"));
            assertThat(http.cancelItems(request)).isNull();
            body.set(template.formatted("DONE",3000,true,"[]"));
            assertThat(http.cancelItems(request)).isNull();
            assertThat(sent.get()).isEqualTo("item-refund-test");
            assertThat(http.cancelItems(request).transactionKey()).isEqualTo("tx-1");
            body.set(partial.replace("Foil return test","other reason"));
            assertThat(http.cancelItems(request)).isNull();
            assertThat(posts.get()).isEqualTo(1);
        } finally {server.stop(0);}
    }

    @Test
    void refundRejectionNeedsMatchingFullBalanceAndLostResponseNeedsZeroBalance() throws Exception {
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        var code=new java.util.concurrent.atomic.AtomicReference<>("REFUND_REJECTED");
        var snapshot=new java.util.concurrent.atomic.AtomicReference<>("DONE");
        server.createContext("/v1/payments/key",exchange->{
            boolean post=exchange.getRequestMethod().equals("POST");
            boolean done=snapshot.get().equals("DONE");
            String body=post ? "{\"code\":\""+code.get()+"\"}" : """
                {"paymentKey":"key","orderId":"order","totalAmount":1000,"status":"%s","balanceAmount":%d}
                """.formatted(snapshot.get(),done?1000:0);
            var bytes=body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type","application/json");
            exchange.sendResponseHeaders(post?400:200,bytes.length);
            try(var out=exchange.getResponseBody()){out.write(bytes);}
        });
        server.start();
        try {
            var http=new TossPaymentGateway(RestClient.builder(),new TossPaymentProperties("toss",
                    "http://127.0.0.1:"+server.getAddress().getPort(),"test_secret",Duration.ofSeconds(3),
                    Duration.ofSeconds(3)),Clock.systemUTC());
            var request=new PaymentGateway.CancelRequest("key","order",1000,"반품","refund:1");
            assertThat(http.cancel(request).status()).isEqualTo(PaymentGateway.ResultStatus.DECLINED);
            code.set("ALREADY_CANCELED_PAYMENT");
            assertThat(http.cancel(request).status()).isEqualTo(PaymentGateway.ResultStatus.UNKNOWN);
            snapshot.set("CANCELED");
            assertThat(http.cancel(request).status()).isEqualTo(PaymentGateway.ResultStatus.APPROVED);
            assertThat(http.cancel(new PaymentGateway.CancelRequest("key","another",1000,"반품","refund:2"))
                    .status()).isEqualTo(PaymentGateway.ResultStatus.UNKNOWN);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unknownOrForeignKeyNeverReleasesAnOrderThatHasAPayment() throws Exception {
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        var orderStatus=new java.util.concurrent.atomic.AtomicInteger(200);
        server.createContext("/v1/payments/",exchange->{
            String path=exchange.getRequestURI().getPath();
            int status=path.endsWith("/foreign")?200:path.endsWith("/missing")?404:orderStatus.get();
            String body=status==200
                    ? "{\"paymentKey\":\"foreign\",\"orderId\":\"another\",\"status\":\"DONE\",\"totalAmount\":1000}"
                    : "{\"code\":\"NOT_FOUND_PAYMENT\"}";
            byte[] bytes=body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type","application/json");
            exchange.sendResponseHeaders(status,bytes.length);
            try(var out=exchange.getResponseBody()){out.write(bytes);}
        });
        server.start();
        try {
            var http=new TossPaymentGateway(RestClient.builder(),new TossPaymentProperties("toss",
                    "http://127.0.0.1:"+server.getAddress().getPort(),"test_secret",Duration.ofSeconds(3),
                    Duration.ofSeconds(3)),Clock.systemUTC());
            for (int status:java.util.List.of(200,500)) {
                orderStatus.set(status);
                for (String key:java.util.List.of("foreign","missing"))
                    assertThat(http.inspect(key,"own",1000)).isEqualTo(PaymentGateway.Review.UNRESOLVED);
            }
            orderStatus.set(404);
            assertThat(http.inspect("foreign","own",1000)).isEqualTo(PaymentGateway.Review.OTHER_ORDER);
            assertThat(http.inspect("missing","own",1000)).isEqualTo(PaymentGateway.Review.MISSING);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void ambiguousConfirmFailureNeverReleasesTheReservation() {
        PaymentGateway.PaymentGatewayResult result =
                gateway.classifyConfirmFailure("ALREADY_PROCESSED_PAYMENT");

        assertThat(result.status()).isEqualTo(PaymentGateway.ResultStatus.UNKNOWN);
    }

    @Test
    void partialCancellationLookupRemainsUnknown() {
        PaymentGateway.PaymentGatewayResult result =
                gateway.classifyProviderStatus("PARTIAL_CANCELED", null, 5_000L);

        assertThat(result.status()).isEqualTo(PaymentGateway.ResultStatus.UNKNOWN);
    }

    @Test
    void refundIsApprovedOnlyWhenTheRemainingBalanceIsZero() {
        var request = new PaymentGateway.CancelRequest("key", "order", 1000L, "취소", "idempotency-key");
        var cancelled = new TossPaymentGateway.TossPaymentResponse(
                "key", "order", 1000L, "카드", null, "CANCELED", null, 0L);
        assertThat(gateway.classifyCancelResponse(request, cancelled).status()).isEqualTo(PaymentGateway.ResultStatus.APPROVED);
        for (String status : java.util.List.of("DONE", "PARTIAL_CANCELED", "ABORTED")) {
            var incomplete = new TossPaymentGateway.TossPaymentResponse(
                    "key", "order", 1000L, "카드", null, status, null, 0L);
            assertThat(gateway.classifyCancelResponse(request, incomplete).status()).isEqualTo(PaymentGateway.ResultStatus.UNKNOWN);
        }
        for (var mismatch : java.util.List.of(
                new TossPaymentGateway.TossPaymentResponse("wrong","order",1000L,null,null,"CANCELED",null,0L),
                new TossPaymentGateway.TossPaymentResponse("key","other",1000L,null,null,"CANCELED",null,0L),
                new TossPaymentGateway.TossPaymentResponse("key","order",999L,null,null,"CANCELED",null,0L),
                new TossPaymentGateway.TossPaymentResponse("key","order",1000L,null,null,"CANCELED",null,1L))) {
            assertThat(gateway.classifyCancelResponse(request, mismatch).status()).isEqualTo(PaymentGateway.ResultStatus.UNKNOWN);
        }
    }

    @Test
    void approvedPaymentCarriesEveryIdentityFieldForServerValidation() {
        PaymentGateway.PaymentGatewayResult result = gateway.map(
                new TossPaymentGateway.TossPaymentResponse(
                        "payment-key", "CH-123456", 13_000L, "간편결제",
                        new TossPaymentGateway.TossEasyPay("토스페이"),
                        "DONE", "2026-08-25T09:00:00+09:00", 13_000L));

        assertThat(result.status()).isEqualTo(PaymentGateway.ResultStatus.APPROVED);
        assertThat(result.identityValidationRequired()).isTrue();
        assertThat(result.paymentKey()).isEqualTo("payment-key");
        assertThat(result.orderId()).isEqualTo("CH-123456");
        assertThat(result.totalAmount()).isEqualTo(13_000L);
        assertThat(result.method()).isEqualTo("간편결제");
        assertThat(result.easyPayProvider()).isEqualTo("토스페이");
    }

    @Test
    void notFoundLookupDoesNotDefinitivelyFailAnUnknownPayment() {
        PaymentGateway.PaymentGatewayResult result =
                gateway.classifyLookupFailure(404, "NOT_FOUND_PAYMENT");

        assertThat(result.status()).isEqualTo(PaymentGateway.ResultStatus.UNKNOWN);
    }
}
