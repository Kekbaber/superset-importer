package com.company.supersetimporter.controller;

import com.company.supersetimporter.model.ArchivePreview;
import com.company.supersetimporter.model.CompareRequest;
import com.company.supersetimporter.model.ImportRequest;
import com.company.supersetimporter.model.Profile;
import com.company.supersetimporter.service.ArchiveService;
import com.company.supersetimporter.service.CompareService;
import com.company.supersetimporter.service.ImportQueueService;
import com.company.supersetimporter.service.ProfileStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
public class ImporterController {

    private static final Set<String> ENDPOINTS = Set.of("assets", "dashboard", "dashboard_only", "chart", "dataset", "database");

    private final ProfileStore profileStore;
    private final ImportQueueService queue;
    private final ArchiveService archiveService;
    private final CompareService compareService;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${app.version:dev}")
    private String version;

    public ImporterController(ProfileStore profileStore, ImportQueueService queue,
                              ArchiveService archiveService, CompareService compareService) {
        this.profileStore = profileStore;
        this.queue = queue;
        this.archiveService = archiveService;
        this.compareService = compareService;
    }

    @GetMapping("/api/version")
    public Map<String, String> version() {
        return Map.of("version", version);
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
        String password = resolvePassword(req.password, req.profile);
        if (req.archives == null || req.archives.isEmpty()) {
            throw new IllegalArgumentException("no archives selected");
        }
        List<Map<String, Object>> results = compareService.compare(baseUrl, username, password, req.archives);
        return Map.of("results", results);
    }

    private String resolvePassword(String password, String profile) {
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
        return effective;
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

        String effectivePassword = resolvePassword(req.password, req.profile);

        if (req.archives == null || req.archives.isEmpty()) {
            throw new IllegalArgumentException("no archives selected");
        }

        // dashboard_only uses assets+sparse: dashboards are sent alone and
        // existing charts/datasets on the target server are reused by uuid.
        compareService.validateDashboardOnly(baseUrl, username, effectivePassword, req.archives);

        Map<String, Map<String, ArchiveService.DatasetTarget>> remaps =
                compareService.resolveDatasetRemaps(baseUrl, username, effectivePassword, req.archives);

        List<String> jobIds = new ArrayList<>();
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
            // Re-attaching datasets to an existing target DB requires sparse import
            // (the archive's own database config must not be imported).
            boolean removeDb = "assets".equals(endpoint) && (spec.removeDb || remapApplied);
            boolean syncColumns = "dataset".equals(endpoint) && spec.syncColumns;
            boolean syncMetrics = "dataset".equals(endpoint) && spec.syncMetrics;

            ArchiveService.Uploaded upload = archiveService.loadUpload(spec.uploadId);
            byte[] filtered = archiveService.buildFiltered(
                    upload.bytes(), endpoint, removeDb, syncColumns, syncMetrics, spec.selection, targetMap);

            String jobId = UUID.randomUUID().toString();
            Path jobDir = archiveService.createJobArchive(jobId, upload.fileName(), filtered);
            String targetName = archiveService.targetName(filtered);
            queue.submit(jobId, jobDir.toString(), upload.fileName(), targetName,
                    baseUrl, username, effectivePassword,
                    endpoint, removeDb, syncColumns, syncMetrics,
                    mapper.writeValueAsString(spec.selection));
            jobIds.add(jobId);
        }

        Map<String, Object> body = Map.of("jobIds", jobIds, "jobId", jobIds.get(0));
        return ResponseEntity.accepted().body(body);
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
}
