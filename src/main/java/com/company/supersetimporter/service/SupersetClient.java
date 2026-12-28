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
    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(300);

    private final HttpClient http;
    private final Duration requestTimeout;

    public SupersetClient() {
        this(DEFAULT_CONNECT_TIMEOUT, DEFAULT_REQUEST_TIMEOUT);
    }

    public SupersetClient(Duration connectTimeout, Duration requestTimeout) {
        CookieManager cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        this.requestTimeout = requestTimeout;
        this.http = HttpClient.newBuilder()
                .cookieHandler(cookieManager)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .build();
    }

    /**
     * Send a request with a hard timeout so a dead connection (e.g. dropped VPN)
     * can never hang the single queue worker forever.
     */
    private HttpResponse<String> send(HttpRequest request) throws Exception {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (java.net.http.HttpTimeoutException e) {
            throw new RuntimeException("Superset request timed out after "
                    + requestTimeout.toSeconds() + " s: " + request.method() + " "
                    + request.uri().getPath());
        } catch (IOException e) {
            throw new RuntimeException("Superset connection failed: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    public String login(String baseUrl, String username, String password) throws Exception {
        String body = MAPPER.writeValueAsString(Map.of(
                "username", username,
                "password", password,
                "provider", "db"));

        HttpResponse<String> resp = send(
                HttpRequest.newBuilder()
                        .uri(URI.create(base(baseUrl) + "/api/v1/security/login"))
                        .timeout(requestTimeout)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build());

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
        HttpResponse<String> resp = send(
                HttpRequest.newBuilder()
                        .uri(URI.create(base(baseUrl) + "/api/v1/security/csrf_token/"))
                        .timeout(requestTimeout)
                        .header("Authorization", "Bearer " + token)
                        .GET()
                        .build());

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

    public void importArchive(String baseUrl, String token, String csrf, byte[] zip,
                              String endpoint, boolean sparse, boolean syncColumns,
                              boolean syncMetrics) throws Exception {
        String ep = endpoint == null ? "assets" : endpoint;
        String path;
        String fileField;
        Map<String, String> fields = new java.util.LinkedHashMap<>();
        switch (ep) {
            case "dashboard" -> {
                path = "/api/v1/dashboard/import/";
                fileField = "formData";
                fields.put("overwrite", "true");
            }
            case "chart" -> {
                path = "/api/v1/chart/import/";
                fileField = "formData";
                fields.put("overwrite", "true");
            }
            case "dataset" -> {
                path = "/api/v1/dataset/import/";
                fileField = "formData";
                fields.put("overwrite", "true");
                if (syncColumns) {
                    fields.put("sync_columns", "true");
                }
                if (syncMetrics) {
                    fields.put("sync_metrics", "true");
                }
            }
            case "database" -> {
                path = "/api/v1/database/import/";
                fileField = "formData";
                fields.put("overwrite", "true");
            }
            case "dashboard_only" -> {
                // assets import with sparse=true reuses existing charts/datasets
                // by uuid and replaces dashboard_slices (removed charts are unlinked).
                path = "/api/v1/assets/import/";
                fileField = "bundle";
                fields.put("sparse", "true");
            }
            default -> {
                path = "/api/v1/assets/import/";
                fileField = "bundle";
                if (sparse) {
                    fields.put("sparse", "true");
                }
            }
        }

        String boundary = "----SupersetImporter" + UUID.randomUUID();
        byte[] body = buildMultipart(boundary, fileField, zip, fields);

        HttpResponse<String> resp = send(
                HttpRequest.newBuilder()
                        .uri(URI.create(base(baseUrl) + path))
                        .timeout(requestTimeout)
                        .header("Authorization", "Bearer " + token)
                        .header("X-CSRFToken", csrf)
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build());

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

    private byte[] buildMultipart(String boundary, String fileField, byte[] zip,
                                  Map<String, String> fields) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] crlf = "\r\n".getBytes(StandardCharsets.UTF_8);
        byte[] dash = "--".getBytes(StandardCharsets.UTF_8);

        out.write(dash);
        out.write(boundary.getBytes(StandardCharsets.UTF_8));
        out.write(crlf);
        out.write(("Content-Disposition: form-data; name=\"" + fileField + "\"; filename=\"export.zip\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write("Content-Type: application/zip\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        out.write(zip);
        out.write(crlf);

        for (Map.Entry<String, String> f : fields.entrySet()) {
            out.write(dash);
            out.write(boundary.getBytes(StandardCharsets.UTF_8));
            out.write(crlf);
            out.write(("Content-Disposition: form-data; name=\"" + f.getKey() + "\"\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(f.getValue().getBytes(StandardCharsets.UTF_8));
            out.write(crlf);
        }

        out.write(dash);
        out.write(boundary.getBytes(StandardCharsets.UTF_8));
        out.write(dash);
        out.write(crlf);

        return out.toByteArray();
    }

    // ---------------------------------------------------------------------
    // Read-only helpers (used for "compare with server")
    // ---------------------------------------------------------------------

    private JsonNode getJson(String baseUrl, String token, String pathAndQuery,
                             boolean allowNotFound) throws Exception {
        HttpResponse<String> resp = send(
                HttpRequest.newBuilder()
                        .uri(URI.create(base(baseUrl) + pathAndQuery))
                        .timeout(requestTimeout)
                        .header("Authorization", "Bearer " + token)
                        .GET()
                        .build());
        if (resp.statusCode() == 404 && allowNotFound) {
            return null;
        }
        if (resp.statusCode() != 200) {
            throw new RuntimeException("GET " + pathAndQuery + " failed ("
                    + resp.statusCode() + "): " + resp.body());
        }
        return MAPPER.readTree(resp.body());
    }

    private static JsonNode unwrap(JsonNode root) {
        if (root != null && root.isObject() && root.has("result")) {
            return root.get("result");
        }
        return root;
    }

    /** Find numeric id of an entity by uuid using the list endpoint filter. */
    public Long findIdByUuid(String baseUrl, String token, String resource, String uuid) throws Exception {
        String q = "(filters:!((col:uuid,opr:eq,value:'" + uuid + "')))";
        String path = "/api/v1/" + resource + "/?q="
                + java.net.URLEncoder.encode(q, StandardCharsets.UTF_8);
        JsonNode root = getJson(baseUrl, token, path, false);
        if (root == null) {
            return null;
        }
        JsonNode ids = root.path("ids");
        if (ids.isArray() && !ids.isEmpty()) {
            return ids.get(0).asLong();
        }
        JsonNode result = root.path("result");
        if (result.isArray() && !result.isEmpty()) {
            return result.get(0).path("id").asLong();
        }
        return null;
    }

    /** GET item by numeric id, returning the inner {@code result} object (or null on 404). */
    public JsonNode getById(String baseUrl, String token, String resource, long id) throws Exception {
        JsonNode root = getJson(baseUrl, token, "/api/v1/" + resource + "/" + id, true);
        return root == null ? null : unwrap(root);
    }

    /** GET item by uuid for resources that support it (charts), or null on 404. */
    public JsonNode getByUuid(String baseUrl, String token, String resource, String uuid) throws Exception {
        JsonNode root = getJson(baseUrl, token, "/api/v1/" + resource + "/" + uuid, true);
        return root == null ? null : unwrap(root);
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
