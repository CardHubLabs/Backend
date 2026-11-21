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

class OnePieceSourceClientTest {
    private HttpServer server;

    @AfterEach
    void stop() { if (server != null) server.stop(0); }

    @Test
    void fetchesEachCategoryAndFallsBackForDocumentedPromoRoute() throws Exception {
        start(false);
        var snapshot = client().fetch();
        assertThat(snapshot.sets()).isEqualTo(1);
        assertThat(snapshot.decks()).isEqualTo(1);
        assertThat(snapshot.rows()).extracting(OnePieceSourceClient.SourceRow::category)
                .containsExactly("set", "deck", "promo", "don");
    }

    @Test
    void emptySetResponseStopsTheEntireSnapshot() throws Exception {
        start(true);
        assertThatThrownBy(() -> client().fetch()).isInstanceOf(IOException.class)
                .hasMessageContaining("Empty set response");
    }

    private OnePieceSourceClient client() {
        return new OnePieceSourceClient(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(), 0);
    }

    private void start(boolean emptySet) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = switch (path) {
                case "/allSets/" -> "[{\"set_id\":\"OP-01\",\"set_name\":\"Set\"}]";
                case "/allDecks/" -> "[{\"structure_deck_id\":\"ST-01\",\"structure_deck_name\":\"Deck\"}]";
                case "/sets/OP-01/" -> emptySet ? "[]" : "[{\"card_set_id\":\"OP01-001\"}]";
                case "/decks/ST-01/", "/allPromoCards/", "/allDonCards/" -> "[{}]";
                default -> "not found";
            };
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(body.equals("not found") ? 404 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }
}
