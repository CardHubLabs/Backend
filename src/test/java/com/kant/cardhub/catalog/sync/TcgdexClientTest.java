package com.kant.cardhub.catalog.sync;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TcgdexClientTest {
    private HttpServer server;
    @AfterEach void stop() { if (server != null) server.stop(0); }

    @Test
    void readsLanguageSpecificResourcesAndRejectsInvalidResponses() throws Exception {
        start();
        var client = client();
        assertThat(client.sets("EN").size()).isEqualTo(1);
        assertThat(client.set("JA", "same-set").path("name").asText()).isEqualTo("日本語");
        assertThat(client.card("JA", "same-set-001").path("localId").asText()).isEqualTo("001");
        assertThatThrownBy(() -> client.sets("JA")).isInstanceOf(IOException.class).hasMessageContaining("Empty");
        assertThatThrownBy(() -> client.card("EN", "wrong")).isInstanceOf(IOException.class).hasMessageContaining("Invalid card response");
    }

    @Test
    void respectsTheServersRetryAfter() throws Exception {
        start();
        assertThatThrownBy(() -> client().card("EN", "limited"))
                .isInstanceOf(TcgdexClient.RateLimitedException.class)
                .satisfies(error -> assertThat(((TcgdexClient.RateLimitedException) error).retrySeconds()).isEqualTo(120));
    }

    private TcgdexClient client() { return new TcgdexClient(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(), 0); }
    private void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = switch (path) {
                case "/en/sets" -> "[{\"id\":\"same-set\",\"name\":\"Set\"}]";
                case "/ja/sets" -> "[]";
                case "/ja/sets/same-set" -> "{\"id\":\"same-set\",\"name\":\"日本語\"}";
                case "/ja/cards/same-set-001" -> "{\"id\":\"same-set-001\",\"localId\":\"001\"}";
                case "/en/cards/wrong" -> "{\"id\":\"different\"}";
                default -> "{}";
            };
            boolean limited = path.equals("/en/cards/limited");
            if (limited) exchange.getResponseHeaders().add("Retry-After", "120");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(limited ? 429 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }
}
