package com.kant.cardhub.payment.api;

import org.junit.jupiter.api.Test;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.time.*;
import java.util.Base64;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class TossWebhookVerifierTest {
    private final String key = "abcd1234".repeat(8);
    private final String raw = "{ \"name\": \"카드\" }";
    private final String time = "2026-12-30T11:00:00+09:00";
    private final Clock clock = Clock.fixed(OffsetDateTime.parse(time).toInstant(), ZoneOffset.UTC);

    private String sign(String sent) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(UTF_8), "HmacSHA256"));
        return "v1:" + Base64.getEncoder().encodeToString(mac.doFinal((raw + ":" + sent).getBytes(UTF_8)));
    }

    @Test void verifiesOriginalBytesAndTimestampBeforeParsing() throws Exception {
        var verifier = new TossWebhookVerifier(clock,key);
        String signature = sign(time);
        assertThat(verifier.valid(raw.getBytes(UTF_8),time,"v1:!, " + signature)).isTrue();
        assertThat(verifier.valid((raw+" ").getBytes(UTF_8),time,signature)).isFalse();
        assertThat(verifier.valid(raw.getBytes(UTF_8),time,null)).isFalse();
        assertThat(verifier.valid(raw.getBytes(UTF_8),null,signature)).isFalse();
        assertThat(new TossWebhookVerifier(clock,"").valid(raw.getBytes(UTF_8),time,signature)).isFalse();
        for (long seconds : new long[]{-301,301}) {
            String sent = clock.instant().plusSeconds(seconds).toString();
            assertThat(verifier.valid(raw.getBytes(UTF_8),sent,sign(sent))).isFalse();
        }
    }
}
