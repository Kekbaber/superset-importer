package com.company.supersetimporter.controller;

import com.company.supersetimporter.model.Profile;
import com.company.supersetimporter.service.ImportQueueService;
import com.company.supersetimporter.service.ProfileStore;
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

import java.util.List;
import java.util.Map;

@RestController
public class ImporterController {

    private final ProfileStore profileStore;
    private final ImportQueueService queue;

    @Value("${app.version:dev}")
    private String version;

    public ImporterController(ProfileStore profileStore, ImportQueueService queue) {
        this.profileStore = profileStore;
        this.queue = queue;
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

    // ---- import queue ----

    @PostMapping("/api/import")
    public ResponseEntity<Map<String, String>> importJob(
            @RequestParam("files") List<MultipartFile> files,
            @RequestParam("baseUrl") String baseUrl,
            @RequestParam("username") String username,
            @RequestParam(value = "password", required = false) String password,
            @RequestParam(value = "profile", required = false) String profile,
            @RequestParam(defaultValue = "true") boolean changeType,
            @RequestParam(defaultValue = "true") boolean removeDb) throws Exception {

        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("base URL is required");
        }
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("username is required");
        }

        String effectivePassword = password;
        if (effectivePassword == null || effectivePassword.isEmpty()) {
            if (profile == null || profile.isBlank()) {
                throw new IllegalArgumentException("password is required (or select a saved profile)");
            }
            Profile saved = profileStore.get(profile);
            if (saved == null) {
                throw new IllegalArgumentException("profile not found: " + profile);
            }
            effectivePassword = saved.getPassword();
            if (effectivePassword == null || effectivePassword.isEmpty()) {
                throw new IllegalArgumentException("profile has no password: " + profile);
            }
        }

        queue.validateUpload(files);

        String jobId = queue.submit(files, baseUrl.trim(), username, effectivePassword, changeType, removeDb);
        return ResponseEntity.accepted().body(Map.of("jobId", jobId));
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
