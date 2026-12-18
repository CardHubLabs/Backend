package com.kant.cardhub.operations;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import java.time.LocalDate;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class MarketplaceRulesTest {
    @Test
    void costAndNetProceedsSurviveRoundingAndNeverCrossGrades() {
        var day=LocalDate.of(2026,12,1);
        var ledger=new CollectionService.Ledger();
        UUID id=UUID.randomUUID();
        var raw=new CollectionService.Segment(id,"NEAR_MINT",null,null,null);
        var psa=new CollectionService.Segment(id,null,"PSA","10",null);
        ledger.apply(new CollectionService.Change(id,null,raw,day,true,1000,0));
        ledger.apply(new CollectionService.Change(id,null,raw,day,true,1001,0));
        ledger.apply(new CollectionService.Change(id,null,psa,day,false,50000,2500));
        var first=ledger.snapshot(day,Map.of());
        assertThat(first.quantity()).isEqualTo(2);
        assertThat(first.cost()).isEqualTo(2001);
        assertThat(first.unpriced()).isEqualTo(2);
        assertThat(first.salesWithoutCost()).isOne();
        assertThat(first.realizedProfit()).isZero();
        ledger.apply(new CollectionService.Change(id,null,raw,day,false,1500,75));
        var prices=List.of(new CollectionService.Quote(day,1200),new CollectionService.Quote(day,1400),
                new CollectionService.Quote(day.plusDays(1),50000));
        var result=ledger.snapshot(day,Map.of(raw,prices));
        assertThat(result.realizedProfit()).isEqualTo(424);
        assertThat(result.cost()).isEqualTo(1000);
        assertThat(result.unrealizedProfit()).isEqualTo(300);
        assertThat(result.quantity()).isOne();
    }

    @Test
    void transactionFeedUsesKoreaDayAndFailsClosedOnRepeatedKeys() {
        var builder=RestClient.builder().baseUrl("https://example.invalid");
        var server=MockRestServiceServer.bindTo(builder).build();
        var day=LocalDate.of(2026,12,1);
        String event="""
            {"transactionKey":"test1","amount":9000,"status":"DONE","currency":"KRW",
             "orderId":"order1","transactionAt":"2026-11-30T15:01:00Z"}
            """;
        server.expect(queryParam("startDate","2026-12-01T00:00:00"))
                .andExpect(queryParam("endDate","2026-12-02T00:00:00"))
                .andRespond(withSuccess("["+event+"]",MediaType.APPLICATION_JSON));
        server.expect(queryParam("limit","1000")).andRespond(withSuccess("["+event+","+event+"]",MediaType.APPLICATION_JSON));
        var client=builder.build();
        assertThat(ReconciliationService.fetch(client,day)).singleElement()
                .satisfies(e->assertThat(e.orderId()).isEqualTo("order1"));
        assertThatThrownBy(()->ReconciliationService.fetch(client,day)).isInstanceOf(IllegalStateException.class);
        server.verify();
    }
}
