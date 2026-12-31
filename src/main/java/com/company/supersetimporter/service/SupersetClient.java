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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;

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
    private static final int ERROR_BODY_PREVIEW = 1000;

    private final HttpClient http;
    private final Duration requestTimeout;
    private final long maxExportBytes;
    private final Map<String, java.util.Optional<Long>> idCache = new java.util.concurrent.ConcurrentHashMap<>();

    public SupersetClient() {
        this(DEFAULT_CONNECT_TIMEOUT, DEFAULT_REQUEST_TIMEOUT);
    }

    public SupersetClient(Duration connectTimeout, Duration requestTimeout) {
        this(connectTimeout, requestTimeout, MAX_EXPORT_BYTES);
    }

    SupersetClient(Duration connectTimeout, Duration requestTimeout, long maxExportBytes) {
        CookieManager cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        this.requestTimeout = requestTimeout;
        this.maxExportBytes = maxExportBytes;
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

    private HttpResponse<byte[]> sendBytesLimited(HttpRequest request, long maxBytes) throws Exception {
        try {
            return http.sendAsync(request, info -> new LimitedBodySubscriber(maxBytes)).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Superset request interrupted: "
                    + request.method() + " " + request.uri().getPath());
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof java.net.http.HttpTimeoutException) {
                throw new RuntimeException("Superset request timed out after "
                        + requestTimeout.toSeconds() + " s: " + request.method() + " "
                        + request.uri().getPath());
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            String message = cause == null || cause.getMessage() == null
                    ? (cause == null ? "unknown" : cause.getClass().getSimpleName())
                    : cause.getMessage();
            throw new RuntimeException("Superset connection failed: " + message);
        }
    }

    private static final class ResponseTooLargeException extends RuntimeException {
        ResponseTooLargeException(long limit) {
            super("export failed: archive is too large (limit " + limit + " bytes)");
        }
    }

    /** Collect a response body while cancelling the exchange as soon as the limit is exceeded. */
    private static final class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final long limit;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private long total;
        private boolean finished;

        LimitedBodySubscriber(long limit) {
            this.limit = limit;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (finished) {
                return;
            }
            for (ByteBuffer buf : items) {
                int n = buf.remaining();
                if (n > limit - total) {
                    finished = true;
                    subscription.cancel();
                    result.completeExceptionally(new ResponseTooLargeException(limit));
                    return;
                }
                if (n == 0) {
                    continue;
                }
                byte[] chunk = new byte[n];
                buf.get(chunk);
                out.write(chunk, 0, n);
                total += n;
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!finished) {
                finished = true;
                result.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!finished) {
                finished = true;
                result.complete(out.toByteArray());
            }
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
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
            throw new RuntimeException("login failed (" + resp.statusCode() + "): " + preview(resp.body()));
        }
        JsonNode root = MAPPER.readTree(resp.body());
        String token = root.path("access_token").asText(null);
        if (token == null) {
            throw new RuntimeException("login: no access_token in response: " + preview(resp.body()));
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
            throw new RuntimeException("csrf failed (" + resp.statusCode() + "): " + preview(resp.body()));
        }
        JsonNode root = MAPPER.readTree(resp.body());
        String csrf = root.path("result").asText(null);
        if (csrf == null) {
            throw new RuntimeException("csrf: no result in response: " + preview(resp.body()));
        }
        return csrf;
    }

    private record ImportTarget(String path, String fileField, Map<String, String> fields) {
    }

    private static ImportTarget importTarget(String endpoint, boolean sparse,
                                             boolean syncColumns, boolean syncMetrics) {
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
        return new ImportTarget(path, fileField, fields);
    }

    public void importArchive(String baseUrl, String token, String csrf, byte[] zip,
                              String endpoint, boolean sparse, boolean syncColumns,
                              boolean syncMetrics) throws Exception {
        ImportTarget target = importTarget(endpoint, sparse, syncColumns, syncMetrics);
        String boundary = "----SupersetImporter" + UUID.randomUUID();
        byte[] body = buildMultipart(boundary, target.fileField(), zip, target.fields());
        sendImport(baseUrl, token, csrf, target, boundary,
                HttpRequest.BodyPublishers.ofByteArray(body));
    }

    /** Stream the archive from disk instead of copying it into a multipart byte[]. */
    public void importArchive(String baseUrl, String token, String csrf, java.nio.file.Path zip,
                              String endpoint, boolean sparse, boolean syncColumns,
                              boolean syncMetrics) throws Exception {
        ImportTarget target = importTarget(endpoint, sparse, syncColumns, syncMetrics);
        String boundary = "----SupersetImporter" + UUID.randomUUID();
        byte[] head = multipartHead(boundary, target.fileField());
        byte[] tail = multipartTail(boundary, target.fields());
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofByteArray(head),
                HttpRequest.BodyPublishers.ofFile(zip),
                HttpRequest.BodyPublishers.ofByteArray(tail));
        sendImport(baseUrl, token, csrf, target, boundary, body);
    }

    private void sendImport(String baseUrl, String token, String csrf, ImportTarget target,
                            String boundary, HttpRequest.BodyPublisher body) throws Exception {
        HttpResponse<String> resp = send(
                HttpRequest.newBuilder()
                        .uri(URI.create(base(baseUrl) + target.path()))
                        .timeout(requestTimeout)
                        .header("Authorization", "Bearer " + token)
                        .header("X-CSRFToken", csrf)
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(body)
                        .build());

        if (resp.statusCode() != 200) {
            throw new RuntimeException("import failed (" + resp.statusCode() + "): " + preview(resp.body()));
        }
        JsonNode root = MAPPER.readTree(resp.body());
        if (root.has("errors")) {
            throw new RuntimeException("import failed: " + preview(resp.body()));
        }
        String message = root.path("message").asText("");
        if (!"OK".equals(message)) {
            throw new RuntimeException("import failed: " + preview(resp.body()));
        }
    }

    private static byte[] multipartHead(String boundary, String fileField) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("--".getBytes(StandardCharsets.UTF_8));
        out.write(boundary.getBytes(StandardCharsets.UTF_8));
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + fileField
                + "\"; filename=\"export.zip\"\r\n").getBytes(StandardCharsets.UTF_8));
        out.write("Content-Type: application/zip\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static byte[] multipartTail(String boundary, Map<String, String> fields) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] crlf = "\r\n".getBytes(StandardCharsets.UTF_8);
        byte[] dash = "--".getBytes(StandardCharsets.UTF_8);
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

    private byte[] buildMultipart(String boundary, String fileField, byte[] zip,
                                  Map<String, String> fields) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(multipartHead(boundary, fileField));
        out.write(zip);
        out.write(multipartTail(boundary, fields));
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
                    + resp.statusCode() + "): " + preview(resp.body()));
        }
        return MAPPER.readTree(resp.body());
    }

    /** Bounded response body preview for error messages (avoids huge logs/DB fields). */
    static String preview(String body) {
        if (body == null || body.isEmpty()) {
            return "";
        }
        if (body.length() <= ERROR_BODY_PREVIEW) {
            return body;
        }
        return body.substring(0, ERROR_BODY_PREVIEW) + "...(truncated, " + body.length() + " chars)";
    }

    private static JsonNode unwrap(JsonNode root) {
        if (root != null && root.isObject() && root.has("result")) {
            return root.get("result");
        }
        return root;
    }

    /** Find numeric id of an entity by uuid using the list endpoint filter. */
    public Long findIdByUuid(String baseUrl, String token, String resource, String uuid) throws Exception {
        if (uuid == null) {
            return null;
        }
        String cacheKey = resource + "|" + uuid;
        java.util.Optional<Long> cached = idCache.get(cacheKey);
        if (cached != null) {
            return cached.orElse(null);
        }
        String q = "(filters:!((col:uuid,opr:eq,value:'" + risonString(uuid) + "')))";
        String path = "/api/v1/" + resource + "/?q="
                + java.net.URLEncoder.encode(q, StandardCharsets.UTF_8);
        JsonNode root = getJson(baseUrl, token, path, false);
        Long resultId = null;
        if (root != null) {
            JsonNode ids = root.path("ids");
            if (ids.isArray() && !ids.isEmpty()) {
                resultId = ids.get(0).asLong();
            } else {
                JsonNode result = root.path("result");
                if (result.isArray() && !result.isEmpty()) {
                    resultId = result.get(0).path("id").asLong();
                }
            }
        }
        idCache.put(cacheKey, java.util.Optional.ofNullable(resultId));
        return resultId;
    }

    /** Escape a value for a single-quoted Rison string (the ! escape character). */
    static String risonString(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("!", "!!").replace("'", "!'");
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

    /**
     * Lightweight list of databases visible to the Superset user, for the UI's
     * target-database picker. Only uuid/name/backend are returned so connection
     * URIs and secrets never reach the browser.
     */
    public List<Map<String, String>> listDatabases(String baseUrl, String token) throws Exception {
        String q = "(page_size:1000,order_column:database_name,order_direction:asc)";
        String path = "/api/v1/database/?q="
                + java.net.URLEncoder.encode(q, StandardCharsets.UTF_8);
        JsonNode root = getJson(baseUrl, token, path, false);
        List<Map<String, String>> result = new ArrayList<>();
        JsonNode list = root == null ? null : root.path("result");
        if (list != null && list.isArray()) {
            for (JsonNode db : list) {
                if (db == null || !db.hasNonNull("uuid")) {
                    continue;
                }
                Map<String, String> item = new LinkedHashMap<>();
                item.put("uuid", db.get("uuid").asText());
                String name = db.hasNonNull("database_name") ? db.get("database_name").asText()
                        : (db.hasNonNull("name") ? db.get("name").asText() : "");
                item.put("name", name);
                item.put("backend", db.hasNonNull("backend") ? db.get("backend").asText() : "");
                result.add(item);
            }
        }
        result.sort(Comparator.comparing(
                m -> m.getOrDefault("name", "").toLowerCase(java.util.Locale.ROOT)));
        return result;
    }

    // ---------------------------------------------------------------------
    // Source server: dashboard catalog and export (profile -> profile transfer)
    // ---------------------------------------------------------------------

    private static final int MAX_EXPORT_BYTES = 200 * 1024 * 1024;

    /**
     * List dashboards visible to the user on the source Superset, with optional
     * title search and paging. Returns only display-safe fields (no connection
     * strings or credentials).
     */
    public Map<String, Object> listDashboards(String baseUrl, String token, String search,
                                              int page, int pageSize) throws Exception {
        int p = Math.max(1, page);
        int size = Math.max(1, Math.min(pageSize, 100));
        StringBuilder q = new StringBuilder();
        // Superset's REST API treats the `page` query parameter as zero-based,
        // while our own API is 1-based (first page = 1).
        q.append("(page:").append(p - 1).append(",page_size:").append(size);
        String term = search == null ? "" : search.trim();
        if (!term.isEmpty()) {
            q.append(",filters:!((col:dashboard_title,opr:ct,value:'")
                    .append(risonString(term)).append("'))");
        }
        q.append(",order_column:dashboard_title,order_direction:asc)");
        String path = "/api/v1/dashboard/?q="
                + java.net.URLEncoder.encode(q.toString(), StandardCharsets.UTF_8);
        JsonNode root = getJson(baseUrl, token, path, false);
        List<Map<String, Object>> items = new ArrayList<>();
        JsonNode list = firstArrayField(root, "result", "items", "dashboards", "data");
        if (list != null) {
            for (JsonNode db : list) {
                Long id = firstLongField(db, "id", "dashboard_id");
                if (id == null) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", id);
                String uuid = firstTextField(db, "uuid", "dashboard_uuid");
                item.put("uuid", uuid);
                String title = firstTextField(db, "dashboard_title", "title", "name");
                item.put("title", title);
                String status = jsonText(db, "status");
                if (status.isEmpty() && db != null && db.hasNonNull("published")) {
                    status = db.get("published").asBoolean() ? "published" : "draft";
                }
                item.put("status", status);
                String changedOn = firstTextField(db, "changed_on", "changed_on_utc",
                        "changed_on_delta_humanized");
                item.put("changedOn", changedOn);
                item.put("tags", jsonNameList(db == null ? null : db.get("tags"), "name"));
                item.put("owners", jsonOwnerList(db == null ? null : db.get("owners")));
                items.add(item);
            }
        }
        long total = items.size();
        if (root != null && root.hasNonNull("count")) {
            total = root.get("count").asLong();
        } else if (root != null && root.hasNonNull("total")) {
            total = root.get("total").asLong();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("page", p);
        result.put("pageSize", size);
        return result;
    }

    private static JsonNode firstArrayField(JsonNode root, String... fields) {
        if (root == null || !root.isObject()) {
            return null;
        }
        for (String field : fields) {
            JsonNode value = root.get(field);
            if (value != null && value.isArray()) {
                return value;
            }
        }
        return null;
    }

    private static Long firstLongField(JsonNode node, String... fields) {
        if (node == null || !node.isObject()) {
            return null;
        }
        for (String field : fields) {
            if (!node.hasNonNull(field)) {
                continue;
            }
            JsonNode value = node.get(field);
            if (value.isNumber()) {
                return value.asLong();
            }
            if (value.isTextual()) {
                try {
                    return Long.parseLong(value.asText().trim());
                } catch (NumberFormatException ignored) {
                    // try next field
                }
            }
        }
        return null;
    }

    private static String firstTextField(JsonNode node, String... fields) {
        if (node == null || !node.isObject()) {
            return "";
        }
        for (String field : fields) {
            String value = jsonText(node, field);
            if (!value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private static String jsonText(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return "";
        }
        JsonNode value = node.get(field);
        if (value.isTextual()) {
            return value.asText();
        }
        if (value.isObject() && value.hasNonNull("value")) {
            return value.get("value").asText();
        }
        return value.isValueNode() ? value.asText() : "";
    }

    private static List<String> jsonNameList(JsonNode arr, String field) {
        List<String> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) {
            return out;
        }
        for (JsonNode n : arr) {
            String name = n.isTextual() ? n.asText() : jsonText(n, field);
            if (!name.isEmpty()) {
                out.add(name);
            }
        }
        return out;
    }

    private static List<String> jsonOwnerList(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) {
            return out;
        }
        for (JsonNode n : arr) {
            if (n.isTextual()) {
                if (!n.asText().isEmpty()) {
                    out.add(n.asText());
                }
                continue;
            }
            String name = jsonText(n, "username");
            if (name.isEmpty()) {
                name = jsonText(n, "name");
            }
            if (name.isEmpty()) {
                String first = jsonText(n, "first_name");
                String last = jsonText(n, "last_name");
                name = (first + " " + last).trim();
            }
            if (!name.isEmpty()) {
                out.add(name);
            }
        }
        return out;
    }

    /**
     * Download a single dashboard export archive from the source Superset.
     * The response must be a ZIP (JSON error payloads from Superset are turned
     * into a readable exception instead of being stored as an archive).
     */
    public byte[] exportDashboardZip(String baseUrl, String token, long dashboardId) throws Exception {
        // /api/v1/dashboard/export/ expects a RISON array of integer ids: !(42) -> [42].
        String q = "!(" + dashboardId + ")";
        String path = "/api/v1/dashboard/export/?q="
                + java.net.URLEncoder.encode(q, StandardCharsets.UTF_8);
        HttpResponse<byte[]> resp = sendBytesLimited(
                HttpRequest.newBuilder()
                        .uri(URI.create(base(baseUrl) + path))
                        .timeout(requestTimeout)
                        .header("Authorization", "Bearer " + token)
                        .GET()
                        .build(),
                maxExportBytes);
        byte[] body = resp.body() == null ? new byte[0] : resp.body();
        if (resp.statusCode() != 200) {
            throw new RuntimeException("export failed (" + resp.statusCode() + "): "
                    + preview(new String(body, StandardCharsets.UTF_8)));
        }
        if (body.length < 4 || body[0] != 'P' || body[1] != 'K') {
            throw new RuntimeException("export failed: response is not a ZIP archive: "
                    + preview(new String(body, StandardCharsets.UTF_8)));
        }
        if (body.length > maxExportBytes) {
            throw new RuntimeException("export failed: archive is too large ("
                    + body.length + " bytes, limit " + maxExportBytes + ")");
        }
        return body;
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
