package com.company.supersetimporter.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * Thin client for the Superset REST API.
 *
 * A single {@link HttpClient} with a {@link CookieManager} is kept for the whole
 * import session, because the CSRF token returned by {@code /api/v1/security/csrf_token/}
 * is bound to a session cookie that must be sent back on the import request.
 */
public class SupersetClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient http;

    public SupersetClient() {
        CookieManager cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        this.http = HttpClient.newBuilder()
                .cookieHandler(cookieManager)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

    public String login(String baseUrl, String username, String password) throws Exception {
        String body = MAPPER.writeValueAsString(Map.of(
                "username", username,
                "password", password,
                "provider", "db"));

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(base(baseUrl) + "/api/v1/security/login"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        if (resp.statusCode() != 200) {
            throw new RuntimeException("login failed (" + resp.statusCode() + "): " + resp.body());
        }
        JsonNode root = MAPPER.readTree(resp.body());
        String token = root.path("access_token").asText(null);
        if (token == null) {
            throw new RuntimeException("login: no access_token in response: " + resp.body());
        }
        return token;
    }

    public String fetchCsrf(String baseUrl, String token) throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(base(baseUrl) + "/api/v1/security/csrf_token/"))
                        .header("Authorization", "Bearer " + token)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        if (resp.statusCode() != 200) {
            throw new RuntimeException("csrf failed (" + resp.statusCode() + "): " + resp.body());
        }
        JsonNode root = MAPPER.readTree(resp.body());
        String csrf = root.path("result").asText(null);
        if (csrf == null) {
            throw new RuntimeException("csrf: no result in response: " + resp.body());
        }
        return csrf;
    }

    public void importZip(String baseUrl, String token, String csrf, byte[] zip, boolean sparse)
            throws Exception {
        String boundary = "----SupersetImporter" + UUID.randomUUID();
        byte[] body = buildMultipart(boundary, zip, sparse);

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(base(baseUrl) + "/api/v1/assets/import/"))
                        .header("Authorization", "Bearer " + token)
                        .header("X-CSRFToken", csrf)
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        if (resp.statusCode() != 200) {
            throw new RuntimeException("import failed (" + resp.statusCode() + "): " + resp.body());
        }
        JsonNode root = MAPPER.readTree(resp.body());
        if (root.has("errors")) {
            throw new RuntimeException("import failed: " + resp.body());
        }
        String message = root.path("message").asText("");
        if (!"OK".equals(message)) {
            throw new RuntimeException("import failed: " + resp.body());
        }
    }

    private byte[] buildMultipart(String boundary, byte[] zip, boolean sparse) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] crlf = "\r\n".getBytes(StandardCharsets.UTF_8);
        byte[] dash = "--".getBytes(StandardCharsets.UTF_8);

        out.write(dash);
        out.write(boundary.getBytes(StandardCharsets.UTF_8));
        out.write(crlf);
        out.write("Content-Disposition: form-data; name=\"bundle\"; filename=\"export.zip\"\r\n"
                .getBytes(StandardCharsets.UTF_8));
        out.write("Content-Type: application/zip\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        out.write(zip);
        out.write(crlf);

        out.write(dash);
        out.write(boundary.getBytes(StandardCharsets.UTF_8));
        out.write(crlf);
        out.write("Content-Disposition: form-data; name=\"sparse\"\r\n\r\n"
                .getBytes(StandardCharsets.UTF_8));
        out.write((sparse ? "true" : "false").getBytes(StandardCharsets.UTF_8));
        out.write(crlf);

        out.write(dash);
        out.write(boundary.getBytes(StandardCharsets.UTF_8));
        out.write(dash);
        out.write(crlf);

        return out.toByteArray();
    }

    private static String base(String baseUrl) {
        String b = baseUrl == null ? "" : baseUrl.trim();
        if (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        if (!b.startsWith("http://") && !b.startsWith("https://")) {
            b = "http://" + b;
        }
        return b;
    }
}
