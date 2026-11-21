package com.kant.cardhub.catalog.sync;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Retrieves a complete snapshot before any catalogue rows are changed. */
@Component
public class OnePieceSourceClient {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper mapper;
    private io.micrometer.core.instrument.MeterRegistry metrics;
    @org.springframework.beans.factory.annotation.Autowired
    public void setMetrics(io.micrometer.core.instrument.MeterRegistry metrics) { this.metrics=metrics; }
    private final String baseUrl;
    private final long delayMs;

    public OnePieceSourceClient(ObjectMapper mapper,
            @Value("${cardhub.catalog.one-piece.base-url:https://optcgapi.com/api}") String baseUrl,
            @Value("${cardhub.catalog.one-piece.request-delay-ms:500}") long delayMs) {
        this.mapper = mapper;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.delayMs = Math.max(0, delayMs);
    }

    public record SourceRow(String category, String setCode, String setName, JsonNode data) {}
    public record Snapshot(List<SourceRow> rows, int sets, int decks) {}

    public Snapshot fetch() throws IOException, InterruptedException {
        JsonNode sets = getArray("/allSets/");
        JsonNode decks = getArray("/allDecks/");
        if (sets.isEmpty() || decks.isEmpty()) throw new IOException("Empty set or starter deck list");
        List<SourceRow> rows = new ArrayList<>();
        for (JsonNode set : sets) {
            String code = required(set, "set_id");
            String name = required(set, "set_name");
            add(rows, "set", code, name, getArray("/sets/" + path(code) + "/"));
        }
        for (JsonNode deck : decks) {
            String code = required(deck, "structure_deck_id");
            String name = required(deck, "structure_deck_name");
            add(rows, "deck", code, name, getArray("/decks/" + path(code) + "/"));
        }
        JsonNode promos;
        try {
            promos = getArray("/allPromos/");
        } catch (NotFoundException missing) {
            promos = getArray("/allPromoCards/");
        }
        add(rows, "promo", "PROMO", "Promotional Cards", promos);
        add(rows, "don", "DON", "DON!! Cards", getArray("/allDonCards/"));
        if (rows.isEmpty()) throw new IOException("Empty card snapshot");
        return new Snapshot(List.copyOf(rows), sets.size(), decks.size());
    }

    private void add(List<SourceRow> out, String category, String code, String name, JsonNode data) throws IOException {
        if (data.isEmpty()) throw new IOException("Empty " + category + " response: " + code);
        data.forEach(row -> out.add(new SourceRow(category, code, name, row)));
    }

    private JsonNode getArray(String path) throws IOException, InterruptedException {
        IOException failure = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (delayMs > 0) Thread.sleep(delayMs);
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                        .timeout(Duration.ofSeconds(45)).header("Accept", "application/json")
                        .header("User-Agent", "CardHub catalog sync/1.0").GET().build();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (metrics != null) {
                    metrics.counter("cardhub.source.requests","provider","OPTCG").increment();
                    metrics.counter("cardhub.source.bytes","provider","OPTCG").increment(response.body().getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
                }
                if (response.statusCode() == 404) throw new NotFoundException(path);
                if (response.statusCode() == 429 || response.statusCode() >= 500) {
                    throw new IOException("Upstream HTTP " + response.statusCode() + " at " + path);
                }
                if (response.statusCode() != 200) throw new IllegalStateException("Upstream HTTP " + response.statusCode() + " at " + path);
                JsonNode body = mapper.readTree(response.body());
                if (body == null || !body.isArray()) throw new IllegalStateException("Expected JSON array at " + path);
                return body;
            } catch (NotFoundException e) {
                throw e;
            } catch (IOException e) {
                failure = e;
                if (attempt < 2) Thread.sleep(1000L << attempt);
            }
        }
        throw failure;
    }

    private static String required(JsonNode row, String field) throws IOException {
        String value = row.path(field).asText("").trim();
        if (value.isEmpty()) throw new IOException("Missing " + field + " in source list");
        return value;
    }
    private static String path(String value) throws IOException {
        if (!value.matches("[A-Za-z0-9_-]+")) throw new IOException("Invalid upstream set identifier");
        return value;
    }
    private static class NotFoundException extends IOException {
        NotFoundException(String path) { super("Not found: " + path); }
    }
}
