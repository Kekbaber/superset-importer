package com.company.supersetimporter.controller;

import com.company.supersetimporter.model.ArchivePreview;
import com.company.supersetimporter.model.CompareRequest;
import com.company.supersetimporter.model.ImportRequest;
import com.company.supersetimporter.model.Profile;
import com.company.supersetimporter.model.SourceDashboardsRequest;
import com.company.supersetimporter.model.SourceExportRequest;
import com.company.supersetimporter.service.ArchiveService;
import com.company.supersetimporter.service.CompareService;
import com.company.supersetimporter.service.ImportQueueService;
import com.company.supersetimporter.service.ProfileStore;
import com.company.supersetimporter.service.SourceTransferService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

@RestController
public class ImporterController {

    private static final Set<String> ENDPOINTS = Set.of("assets", "dashboard", "dashboard_only", "chart", "dataset", "database");

    private final ProfileStore profileStore;
    private final ImportQueueService queue;
    private final ArchiveService archiveService;
    private final CompareService compareService;
    private final SourceTransferService sourceTransferService;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConcurrentHashMap<String, CompletableFuture<List<Map<String, Object>>>> inflightCompares =
            new ConcurrentHashMap<>();

    @Value("${app.version:dev}")
    private String version;

    public ImporterController(ProfileStore profileStore, ImportQueueService queue,
                              ArchiveService archiveService, CompareService compareService) {
        this(profileStore, queue, archiveService, compareService,
                new SourceTransferService(archiveService, 15, 180));
    }

    @Autowired
    public ImporterController(ProfileStore profileStore, ImportQueueService queue,
                              ArchiveService archiveService, CompareService compareService,
                              SourceTransferService sourceTransferService) {
        this.profileStore = profileStore;
        this.queue = queue;
        this.archiveService = archiveService;
        this.compareService = compareService;
        this.sourceTransferService = sourceTransferService;
    }

    @GetMapping("/api/version")
    public Map<String, String> version() {
        return Map.of("version", version);
    }

    @GetMapping("/api/changelog")
    public List<Map<String, Object>> changelog() throws IOException {
        ClassPathResource resource = new ClassPathResource("changelog.json");
        if (!resource.exists()) {
            return List.of();
        }
        try (java.io.InputStream in = resource.getInputStream()) {
            return mapper.readValue(in, new TypeReference<List<Map<String, Object>>>() { });
        }
    }

    // ---- profiles ----

    @GetMapping("/api/profiles")
    public List<Profile> profiles() {
        return profileStore.list();
    }

    @PostMapping("/api/profiles")
    public List<Profile> saveProfile(@RequestBody Profile p) throws Exception {
        profileStore.save(p);
        return profileStore.list();
    }

    @DeleteMapping("/api/profiles/{name}")
    public List<Profile> deleteProfile(@PathVariable String name) throws Exception {
        profileStore.delete(name);
        return profileStore.list();
    }

    // ---- archives preview ----

    @PostMapping(value = "/api/archives/preview", consumes = "multipart/form-data")
    public List<ArchivePreview> preview(@RequestParam("files") List<MultipartFile> files) {
        return archiveService.storeAndPreview(files);
    }

    // ---- source server (transfer tab) ----

    @PostMapping("/api/source/dashboards")
    public Map<String, Object> sourceDashboards(@RequestBody SourceDashboardsRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String baseUrl = req.baseUrl == null ? "" : req.baseUrl.trim();
        String username = req.username == null ? "" : req.username;
        if (baseUrl.isBlank()) {
            throw new IllegalArgumentException("base URL is required");
        }
        if (username.isBlank()) {
            throw new IllegalArgumentException("username is required");
        }
        String password = resolvePassword(req.password, req.profile, baseUrl, username);
        return sourceTransferService.listDashboards(baseUrl, username, password,
                req.search, req.page, req.pageSize);
    }

    @PostMapping("/api/source/export")
    public ArchivePreview sourceExport(@RequestBody SourceExportRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("request body is required");
        }
        if (req.id == null) {
            throw new IllegalArgumentException("dashboard id is required");
        }
        String baseUrl = req.baseUrl == null ? "" : req.baseUrl.trim();
        String username = req.username == null ? "" : req.username;
        if (baseUrl.isBlank()) {
            throw new IllegalArgumentException("base URL is required");
        }
        if (username.isBlank()) {
            throw new IllegalArgumentException("username is required");
        }
        String password = resolvePassword(req.password, req.profile, baseUrl, username);
        return sourceTransferService.exportDashboard(baseUrl, username, password, req.id);
    }

    @PostMapping("/api/superset/databases")
    public List<Map<String, String>> targetDatabases(@RequestBody CompareRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String baseUrl = req.baseUrl == null ? "" : req.baseUrl.trim();
        String username = req.username == null ? "" : req.username;
        if (baseUrl.isBlank()) {
            throw new IllegalArgumentException("base URL is required");
        }
        if (username.isBlank()) {
            throw new IllegalArgumentException("username is required");
        }
        String password = resolvePassword(req.password, req.profile, baseUrl, username);
        return compareService.listDatabases(baseUrl, username, password);
    }

    @PostMapping("/api/archives/compare")
    public Map<String, Object> compare(@RequestBody CompareRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String baseUrl = req.baseUrl == null ? "" : req.baseUrl.trim();
        String username = req.username == null ? "" : req.username;
        if (baseUrl.isBlank()) {
            throw new IllegalArgumentException("base URL is required");
        }
        if (username.isBlank()) {
            throw new IllegalArgumentException("username is required");
        }
        String password = resolvePassword(req.password, req.profile, baseUrl, username);
        if (req.archives == null || req.archives.isEmpty()) {
            throw new IllegalArgumentException("no archives selected");
        }
        for (ImportRequest.ArchiveSpec spec : req.archives) {
            if (spec == null || spec.uploadId == null || spec.uploadId.isBlank()) {
                throw new IllegalArgumentException("uploadId is required for every archive");
            }
            String endpoint = spec.endpoint == null ? "assets" : spec.endpoint;
            if (!ENDPOINTS.contains(endpoint)) {
                throw new IllegalArgumentException("unknown endpoint: " + endpoint);
            }
        }
        String key = compareKey(baseUrl, username, password, req.archives);
        CompletableFuture<List<Map<String, Object>>> mine = new CompletableFuture<>();
        CompletableFuture<List<Map<String, Object>>> existing = inflightCompares.putIfAbsent(key, mine);
        if (existing != null) {
            try {
                return Map.of("results", existing.join());
            } catch (CompletionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalArgumentException("compare failed: "
                        + (cause == null ? e.getMessage() : cause.getMessage()));
            }
        }
        try {
            List<Map<String, Object>> results = compareService.compare(baseUrl, username, password, req.archives);
            mine.complete(results);
            return Map.of("results", results);
        } catch (RuntimeException | Error e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inflightCompares.remove(key, mine);
        }
    }

    private String compareKey(String baseUrl, String username, String password,
                              List<ImportRequest.ArchiveSpec> archives) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("baseUrl", baseUrl);
            payload.put("username", username);
            payload.put("password", password);
            payload.put("archives", archives);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    mapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("cannot build compare key", e);
        }
    }

    private String resolvePassword(String password, String profile, String baseUrl, String username) {
        if (password != null && !password.isEmpty()) {
            return password;
        }
        if (profile == null || profile.isBlank()) {
            throw new IllegalArgumentException("password is required (or select a saved profile)");
        }
        Profile saved = profileStore.get(profile);
        if (saved == null) {
            throw new IllegalArgumentException("profile not found: " + profile);
        }
        String effective = saved.getPassword();
        if (effective == null || effective.isEmpty()) {
            throw new IllegalArgumentException("profile has no password: " + profile);
        }
        // A stored password may only be sent to the server/user it was saved for;
        // otherwise a request could exfiltrate it to an arbitrary baseUrl.
        if (!normalizeBaseUrl(saved.getBaseUrl()).equals(normalizeBaseUrl(baseUrl))) {
            throw new IllegalArgumentException("profile '" + profile + "' belongs to "
                    + saved.getBaseUrl() + "; enter the password explicitly to use another base URL");
        }
        if (saved.getUsername() == null || !saved.getUsername().equals(username)) {
            throw new IllegalArgumentException("profile '" + profile + "' belongs to user "
                    + saved.getUsername() + "; enter the password explicitly to use another username");
        }
        return effective;
    }

    private static String normalizeBaseUrl(String url) {
        String b = url == null ? "" : url.trim();
        while (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        if (!b.startsWith("http://") && !b.startsWith("https://")) {
            b = "http://" + b;
        }
        return b;
    }

    // ---- import queue ----

    @PostMapping("/api/import")
    public ResponseEntity<Map<String, Object>> importJob(@RequestBody ImportRequest req) throws Exception {
        if (req == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String baseUrl = req.baseUrl == null ? "" : req.baseUrl.trim();
        String username = req.username == null ? "" : req.username;
        if (baseUrl.isBlank()) {
            throw new IllegalArgumentException("base URL is required");
        }
        if (username.isBlank()) {
            throw new IllegalArgumentException("username is required");
        }

        String effectivePassword = resolvePassword(req.password, req.profile, baseUrl, username);
        String lang = ImportQueueService.normalizeLang(req.lang);

        if (req.archives == null || req.archives.isEmpty()) {
            throw new IllegalArgumentException("no archives selected");
        }

        // dashboard_only uses assets+sparse: dashboards are sent alone and
        // existing charts/datasets on the target server are reused by uuid.
        compareService.validateDashboardOnly(baseUrl, username, effectivePassword, req.archives);

        Map<String, Map<String, ArchiveService.DatasetTarget>> remaps =
                compareService.resolveDatasetRemaps(baseUrl, username, effectivePassword, req.archives);

        // Prepare (validate + build + write) every archive first. If any archive
        // fails validation, nothing has been submitted to the queue yet and all
        // created job directories can be rolled back.
        List<PreparedJob> prepared = new ArrayList<>();
        List<Path> createdDirs = new ArrayList<>();
        Set<Path> submittedDirs = new java.util.HashSet<>();
        List<String> jobIds = new ArrayList<>();
        try {
            for (ImportRequest.ArchiveSpec spec : req.archives) {
                if (spec == null || spec.uploadId == null || spec.uploadId.isBlank()) {
                    throw new IllegalArgumentException("uploadId is required for every archive");
                }
                String endpoint = spec.endpoint == null ? "assets" : spec.endpoint;
                if (!ENDPOINTS.contains(endpoint)) {
                    throw new IllegalArgumentException("unknown endpoint: " + endpoint);
                }
                Map<String, ArchiveService.DatasetTarget> targetMap =
                        remaps.getOrDefault(spec.uploadId, Map.of());
                boolean remapApplied = "assets".equals(endpoint) && !targetMap.isEmpty();
                boolean dbOverrideRequested = "assets".equals(endpoint)
                        && spec.dbOverrides != null && !spec.dbOverrides.isEmpty();
                // Re-attaching datasets to an existing target DB requires sparse import
                // (the archive's own database config must not be imported).
                boolean removeDb = "assets".equals(endpoint)
                        && (spec.removeDb || remapApplied || dbOverrideRequested);
                boolean syncColumns = "dataset".equals(endpoint) && spec.syncColumns;
                boolean syncMetrics = "dataset".equals(endpoint) && spec.syncMetrics;

                Path sourceZip = archiveService.uploadZipPath(spec.uploadId);
                String fileName = sourceZip.getFileName().toString();

                String jobId = UUID.randomUUID().toString();
                ArchiveService.JobArchive jobArchive = archiveService.createJobArchiveFrom(
                        jobId, fileName, sourceZip, endpoint, removeDb, syncColumns, syncMetrics,
                        spec.selection, targetMap);
                createdDirs.add(jobArchive.dir());
                archiveService.storeSourceArchive(jobArchive.dir(), sourceZip);
                String targetName = archiveService.targetName(jobArchive.zipFile());
                String dbOverridesJson = dbOverrideRequested
                        ? mapper.writeValueAsString(spec.dbOverrides) : null;
                prepared.add(new PreparedJob(jobId, jobArchive.dir(), fileName, targetName,
                        endpoint, removeDb, syncColumns, syncMetrics,
                        mapper.writeValueAsString(spec.selection), dbOverridesJson));
            }

            for (PreparedJob p : prepared) {
                queue.submit(p.jobId(), p.jobDir().toString(), p.fileName(), p.targetName(),
                        baseUrl, username, effectivePassword, p.endpoint(),
                        p.removeDb(), p.syncColumns(), p.syncMetrics(), p.selectionJson(),
                        p.dbOverridesJson(), lang);
                submittedDirs.add(p.jobDir());
                jobIds.add(p.jobId());
            }
        } catch (Exception e) {
            // Never delete an archive directory of a job that has already been
            // accepted by the queue; only clean up not-yet-submitted preparations.
            for (Path dir : createdDirs) {
                if (!submittedDirs.contains(dir)) {
                    deleteJobDir(dir);
                }
            }
            throw e;
        }

        Map<String, Object> body = Map.of("jobIds", jobIds, "jobId", jobIds.get(0));
        return ResponseEntity.accepted().body(body);
    }

    private record PreparedJob(String jobId, Path jobDir, String fileName, String targetName,
                               String endpoint, boolean removeDb, boolean syncColumns,
                               boolean syncMetrics, String selectionJson, String dbOverridesJson) {
    }

    private void deleteJobDir(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    @GetMapping("/api/jobs")
    public List<Map<String, Object>> jobs(@RequestParam(defaultValue = "50") int limit) {
        return queue.listJobs(limit);
    }

    @GetMapping("/api/jobs/{id}")
    public Map<String, Object> job(@PathVariable String id, @RequestParam(defaultValue = "0") int since) {
        return queue.getJob(id, since);
    }

    @PostMapping("/api/jobs/{id}/retry")
    public ResponseEntity<Map<String, String>> retry(@PathVariable String id) {
        String jobId = queue.retry(id);
        return ResponseEntity.accepted().body(Map.of("jobId", jobId));
    }

    @GetMapping("/api/jobs/{id}/archive")
    public ResponseEntity<Resource> downloadArchive(@PathVariable String id) {
        return zipResponse(queue.jobArchive(id));
    }

    @GetMapping("/api/jobs/{id}/source")
    public ResponseEntity<Resource> downloadSource(@PathVariable String id) {
        return zipResponse(queue.jobSource(id));
    }

    @PostMapping("/api/jobs/{id}/reuse")
    public ArchivePreview reuse(@PathVariable String id) {
        return archiveService.restoreUpload(queue.jobSource(id));
    }

    private ResponseEntity<Resource> zipResponse(Path zip) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/zip"));
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(zip.getFileName().toString()).build());
        return ResponseEntity.ok().headers(headers).body(new FileSystemResource(zip));
    }
}
