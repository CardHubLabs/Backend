package com.kant.cardhub.payment.api;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;

@Component
public final class TossWebhookVerifier {
    private final Clock clock;
    private final SecretKeySpec key;

    public TossWebhookVerifier(Clock clock, @Value("${TOSS_SECURITY_KEY:}") String securityKey) {
        this.clock = clock;
        // Toss uses the original UTF-8 security key string for webhook signatures.
        this.key = securityKey.matches("[0-9a-fA-F]{64}")
                ? new SecretKeySpec(securityKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256") : null;
    }

    boolean valid(byte[] body, String time, String signatures) {
        if (key == null || time == null || signatures == null || time.length() > 64 || signatures.length() > 4096)
            return false;
        try {
            var sent = OffsetDateTime.parse(time).toInstant();
            if (Duration.between(sent, clock.instant()).abs().compareTo(Duration.ofMinutes(5)) > 0) return false;
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            mac.update(body);
            byte[] expected = mac.doFinal((":" + time).getBytes(StandardCharsets.UTF_8));
            for (String entry : signatures.split(",")) {
                String signature = entry.trim();
                if (!signature.startsWith("v1:")) continue;
                try {
                    if (MessageDigest.isEqual(expected, Base64.getDecoder().decode(signature.substring(3)))) return true;
                } catch (IllegalArgumentException ignored) {
                    // Multiple signatures can be present during key rotation.
                }
            }
            return false;
        } catch (DateTimeParseException invalidTime) {
            return false;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Webhook verification unavailable", e);
        }
    }
}
