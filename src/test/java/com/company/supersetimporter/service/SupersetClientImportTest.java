package com.company.supersetimporter.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SupersetClientImportTest {

    @TempDir
    Path tmp;

    @Test
    void importArchiveStreamsZipFromDisk() throws Exception {
        AtomicReference<String> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/assets/import/", exchange -> {
            received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"message\":\"OK\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            Path zip = tmp.resolve("a.zip");
            Files.writeString(zip, "PK-test-zip-content");
            SupersetClient client = new SupersetClient(Duration.ofSeconds(2), Duration.ofSeconds(2));
            client.importArchive("http://127.0.0.1:" + server.getAddress().getPort(),
                    "token", "csrf", zip, "assets", true, false, false);

            String body = received.get();
            assertTrue(body.contains("PK-test-zip-content"), body.substring(0, Math.min(200, body.length())));
            assertTrue(body.contains("name=\"sparse\""), body);
            assertTrue(body.contains("name=\"bundle\""), body);
        } finally {
            server.stop(0);
        }
    }
}
