package com.kant.cardhub.catalog.sync;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/** A deliberately serial client; the worker holds a cross-process lock while using it. */
@Component
public class TcgdexClient {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper mapper;
    private io.micrometer.core.instrument.MeterRegistry metrics;
    @org.springframework.beans.factory.annotation.Autowired
    public void setMetrics(io.micrometer.core.instrument.MeterRegistry metrics) { this.metrics=metrics; }
    private final String baseUrl;
    private final long delayMs;

    public TcgdexClient(ObjectMapper mapper,
                        @Value("${cardhub.catalog.tcgdex.base-url:https://api.tcgdex.net/v2}") String baseUrl,
                        @Value("${cardhub.catalog.tcgdex.request-delay-ms:500}") long delayMs) {
        this.mapper = mapper;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.delayMs = Math.max(0, delayMs);
    }

    public JsonNode sets(String language) throws IOException, InterruptedException {
        JsonNode result = get(language, "/sets");
        if (!result.isArray() || result.isEmpty()) throw new IOException("Empty or invalid set list: " + language);
        return result;
    }

    public JsonNode set(String language, String id) throws IOException, InterruptedException {
        JsonNode result = get(language, "/sets/" + segment(id));
        if (!result.isObject() || !id.equals(text(result, "id"))) throw new IOException("Invalid set response: " + id);
        return result;
    }

    public JsonNode card(String language, String id) throws IOException, InterruptedException {
        JsonNode result = get(language, "/cards/" + segment(id));
        if (!result.isObject() || !id.equals(text(result, "id"))) throw new IOException("Invalid card response: " + id);
        return result;
    }

    private JsonNode get(String language, String path) throws IOException, InterruptedException {
        if (!language.equals("EN") && !language.equals("JA")) throw new IllegalArgumentException("Unsupported language");
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (delayMs > 0) Thread.sleep(delayMs);
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/" + language.toLowerCase(Locale.ROOT) + path))
                        .timeout(Duration.ofSeconds(45)).header("Accept", "application/json")
                        .header("User-Agent", "CardHub catalog sync/1.0").GET().build();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (metrics != null) {
                    metrics.counter("cardhub.source.requests","provider","TCGDEX").increment();
                    metrics.counter("cardhub.source.bytes","provider","TCGDEX").increment(response.body().getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
                }
                if (response.statusCode() == 429) {
                    long seconds = response.headers().firstValue("Retry-After").map(TcgdexClient::retrySeconds).orElse(60L);
                    throw new RateLimitedException(seconds);
                }
                if (response.statusCode() >= 500) throw new IOException("TCGdex HTTP " + response.statusCode());
                if (response.statusCode() != 200) throw new PermanentResponseException("TCGdex HTTP " + response.statusCode());
                JsonNode json = mapper.readTree(response.body());
                if (json == null) throw new IOException("Empty JSON response");
                return json;
            } catch (RateLimitedException | PermanentResponseException e) {
                throw e;
            } catch (IOException e) {
                last = e;
                if (attempt < 2) Thread.sleep(1000L << attempt);
            }
        }
        throw last;
    }

    static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull() || !value.isValueNode()) return null;
        String result = value.asText("").trim();
        return result.isEmpty() ? null : result;
    }
    private static String segment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
    private static long retrySeconds(String value) {
        try { return Math.clamp(Long.parseLong(value.trim()), 1, 86400); }
        catch (NumberFormatException e) {
            try {
                Instant retry = ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                return Math.clamp(Duration.between(Instant.now(), retry).getSeconds(), 1, 86400);
            } catch (DateTimeParseException invalidDate) { return 60; }
        }
    }
    public static final class RateLimitedException extends IOException {
        private final long retrySeconds;
        RateLimitedException(long retrySeconds) { super("TCGdex rate limited the request"); this.retrySeconds = retrySeconds; }
        public long retrySeconds() { return retrySeconds; }
    }
    private static final class PermanentResponseException extends IOException {
        PermanentResponseException(String message) { super(message); }
    }
}
