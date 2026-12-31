package com.company.supersetimporter.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SupersetClientSourceTest {

    private static String baseUrl(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void listDashboardsParsesFieldsAndSearchFilter() throws Exception {
        AtomicReference<String> receivedQuery = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/dashboard/", exchange -> {
            receivedQuery.set(exchange.getRequestURI().getRawQuery());
            String body = """
                    {"count":2,"result":[
                      {"id":7,"uuid":"u-1","dashboard_title":"Sales overview","status":"published",
                       "changed_on":"2026-01-02T10:00:00","tags":[{"name":"prod"}],
                       "owners":[{"username":"alice"}]},
                      {"id":9,"uuid":"u-2","dashboard_title":"Draft board","published":false,
                       "changed_on_delta_humanized":"2 days ago","tags":["x"],"owners":[]}
                    ]}
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            SupersetClient client = new SupersetClient(java.time.Duration.ofSeconds(2), java.time.Duration.ofSeconds(2));
            Map<String, Object> res = client.listDashboards(baseUrl(server), "token", "Sales", 1, 25);

            String query = java.net.URLDecoder.decode(receivedQuery.get(), StandardCharsets.UTF_8);
            assertTrue(query.contains("filters:!((col:dashboard_title,opr:ct,value:'Sales'))"), query);
            assertTrue(query.contains("page_size:25"), query);
            assertTrue(query.contains("page:0"), query);

            // Internal page 2 is sent to Superset as page:1 (zero-based paging).
            client.listDashboards(baseUrl(server), "token", "Sales", 2, 25);
            String query2 = java.net.URLDecoder.decode(receivedQuery.get(), StandardCharsets.UTF_8);
            assertTrue(query2.contains("page:1"), query2);

            assertEquals(2L, res.get("total"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) res.get("items");
            assertEquals(2, items.size());
            assertEquals(7L, items.get(0).get("id"));
            assertEquals("Sales overview", items.get(0).get("title"));
            assertEquals("published", items.get(0).get("status"));
            assertEquals(List.of("prod"), items.get(0).get("tags"));
            assertEquals(List.of("alice"), items.get(0).get("owners"));
            assertEquals("draft", items.get(1).get("status"));
            assertEquals("2 days ago", items.get(1).get("changedOn"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void listDashboardsAcceptsAlternateFieldNames() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/dashboard/", exchange -> {
            String body = """
                    {"total":1,"items":[
                      {"dashboard_id":"15","dashboard_uuid":"u-9","title":"Alt board",
                       "published":true,"changed_on_utc":"2026-02-03T10:00:00"}
                    ]}
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            SupersetClient client = new SupersetClient(java.time.Duration.ofSeconds(2), java.time.Duration.ofSeconds(2));
            Map<String, Object> res = client.listDashboards(baseUrl(server), "token", "", 1, 10);

            assertEquals(1L, res.get("total"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) res.get("items");
            assertEquals(1, items.size());
            assertEquals(15L, items.get(0).get("id"));
            assertEquals("u-9", items.get(0).get("uuid"));
            assertEquals("Alt board", items.get(0).get("title"));
            assertEquals("published", items.get(0).get("status"));
            assertEquals("2026-02-03T10:00:00", items.get(0).get("changedOn"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void exportDashboardZipAbortsResponseLargerThanLimit() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/dashboard/export/", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/zip");
            exchange.sendResponseHeaders(200, 0);
            try {
                exchange.getResponseBody().write(new byte[]{'P', 'K', 3, 4});
                byte[] chunk = new byte[256];
                for (int i = 0; i < 64; i++) {
                    exchange.getResponseBody().write(chunk);
                    exchange.getResponseBody().flush();
                }
            } catch (java.io.IOException ignored) {
                // client cancelled the exchange at the size limit
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            SupersetClient client = new SupersetClient(
                    java.time.Duration.ofSeconds(2), java.time.Duration.ofSeconds(2), 1024);
            RuntimeException ex = assertThrows(RuntimeException.class,
                    () -> client.exportDashboardZip(baseUrl(server), "tok", 42));
            assertTrue(ex.getMessage().contains("too large"), ex.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void exportDashboardZipReturnsBytesAndRejectsNonZip() throws Exception {
        AtomicReference<String> receivedPath = new AtomicReference<>();
        AtomicReference<String> receivedAuth = new AtomicReference<>();
        byte[] zipBytes = new byte[] {'P', 'K', 3, 4, 0, 0};
        boolean[] bad = {false};
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/dashboard/export/", exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            if (query.contains("43")) {
                byte[] json = "{\"message\":\"not a zip\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, json.length);
                exchange.getResponseBody().write(json);
                exchange.close();
                return;
            }
            receivedPath.set(query);
            receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = bad[0]
                    ? "{\"message\":\"Forbidden\"}".getBytes(StandardCharsets.UTF_8)
                    : zipBytes;
            exchange.sendResponseHeaders(bad[0] ? 403 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            SupersetClient client = new SupersetClient(java.time.Duration.ofSeconds(2), java.time.Duration.ofSeconds(2));
            byte[] got = client.exportDashboardZip(baseUrl(server), "tok", 42);
            assertEquals(zipBytes.length, got.length);
            assertEquals("Bearer tok", receivedAuth.get());
            String q = java.net.URLDecoder.decode(receivedPath.get(), StandardCharsets.UTF_8);
            assertTrue(q.contains("q=!(42)"), q);
            org.junit.jupiter.api.Assertions.assertFalse(q.contains("!(id:42)"), q);

            assertThrows(RuntimeException.class,
                    () -> client.exportDashboardZip(baseUrl(server), "tok", 43));

            bad[0] = true;
            assertThrows(RuntimeException.class,
                    () -> client.exportDashboardZip(baseUrl(server), "tok", 42));
        } finally {
            server.stop(0);
        }
    }
}
