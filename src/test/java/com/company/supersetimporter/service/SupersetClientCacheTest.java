package com.company.supersetimporter.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SupersetClientCacheTest {

    @Test
    void risonStringEscapesQuotesAndBang() {
        assertEquals("a!'b!!c", SupersetClient.risonString("a'b!c"));
    }

    @Test
    void findIdByUuidIsCachedWithinClient() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{\"result\":[{\"id\":42}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            SupersetClient client = new SupersetClient(Duration.ofSeconds(2), Duration.ofSeconds(2));
            String base = "http://127.0.0.1:" + server.getAddress().getPort();

            assertEquals(42L, client.findIdByUuid(base, "t", "dataset", "u1"));
            assertEquals(42L, client.findIdByUuid(base, "t", "dataset", "u1"));
            assertEquals(1, requests.get());

            client.findIdByUuid(base, "t", "dataset", "u2");
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }
}
