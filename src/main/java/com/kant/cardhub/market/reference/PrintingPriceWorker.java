package com.kant.cardhub.market.reference;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Duration;

@Component
@ConditionalOnProperty(name={"cardhub.worker.enabled","cardhub.tcggraph.enabled"},havingValue="true")
public class PrintingPriceWorker {
    private final PrintingPrices mappings;
    private final ReferencePriceStore prices;
    private final RestClient client;
    public PrintingPriceWorker(PrintingPrices mappings, ReferencePriceStore prices,
                               @Value("${cardhub.tcggraph.key:}") String key) {
        if (key.isBlank()) throw new IllegalStateException("TCGGRAPH_API_KEY is required");
        this.mappings=mappings;
        this.prices=prices;
        var factory=new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(10));
        client=RestClient.builder().baseUrl("https://api.tcggraph.com").requestFactory(factory)
                .defaultHeaders(h->h.setBearerAuth(key)).build();
    }

    @Scheduled(fixedDelayString="${cardhub.tcggraph.delay-ms:30000}")
    public void refresh() {
        mappings.next().ifPresent(target->{
            prices.attempted("TCGGRAPH");
            try {
                var response=client.get().uri("/v1/cards/{product}",target.product()).retrieve().body(JsonNode.class);
                mappings.apply(target,response);
            } catch (RuntimeException ex) {
                mappings.failed(target);
            }
        });
    }
}
