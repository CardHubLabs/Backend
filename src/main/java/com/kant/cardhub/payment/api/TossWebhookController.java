package com.kant.cardhub.payment.api;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.payment.application.TossWebhookService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/webhooks/toss")
public class TossWebhookController {

    private final TossWebhookService webhookService;

    private final TossWebhookVerifier verifier;
    private final tools.jackson.databind.ObjectMapper json;

    public TossWebhookController(TossWebhookService webhookService, TossWebhookVerifier verifier,
                                 tools.jackson.databind.ObjectMapper json) {
        this.webhookService = webhookService;
        this.verifier = verifier;
        this.json = json;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<WebhookAck>> receive(
            @RequestHeader(name = "tosspayments-webhook-transmission-id", required = false)
            String transmissionId,
            @RequestHeader(name = "tosspayments-webhook-transmission-time", required = false) String sent,
            @RequestHeader(name = "tosspayments-webhook-signature", required = false) String signatures,
            @RequestBody byte[] body
    ) {
        if (body.length > 262144) return ResponseEntity.status(413).build();
        if (!verifier.valid(body,sent,signatures)) return ResponseEntity.status(401).build();
        TossWebhookRequest request;
        try {
            request = json.readValue(body, TossWebhookRequest.class);
        } catch (tools.jackson.core.JacksonException malformed) {
            return ResponseEntity.badRequest().build();
        }
        if (request == null) return ResponseEntity.badRequest().build();
        boolean enqueued = webhookService.accept(
                transmissionId,
                request.eventType(),
                request.data()
        );
        return ResponseEntity.ok(ApiResponse.success(new WebhookAck(enqueued)));
    }

    public record TossWebhookRequest(String eventType, Map<String, Object> data) {
    }

    public record WebhookAck(boolean reconciliationEnqueued) {
    }
}
