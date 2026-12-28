package com.company.supersetimporter.service;

import com.company.supersetimporter.model.Job;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * Sequential import queue: one job at a time (FIFO). Each job is persisted to
 * SQLite (history), its archives are kept under {@code uploads/}, and a copy of
 * the log is written to {@code logs/}.
 */
@Service
public class ImportQueueService {

    private final JobStore store;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ConcurrentHashMap<String, Job> active = new ConcurrentHashMap<>();

    private final Path uploadsDir;
    private final Path logsDir;
    private final int retentionJobs;
    private final int retentionDays;
    private final int maxFiles;
    private final int maxEntries;
    private final long maxUncompressedBytes;

    public ImportQueueService(
            JobStore store,
            @Value("${importer.uploads-dir:./data/uploads}") String uploads,
            @Value("${importer.logs-dir:./data/logs}") String logs,
            @Value("${importer.retention-jobs:50}") int retentionJobs,
            @Value("${importer.retention-days:30}") int retentionDays,
            @Value("${importer.max-files:100}") int maxFiles,
            @Value("${importer.max-zip-entries:1000}") int maxEntries,
            @Value("${importer.max-uncompressed-mb:500}") int maxUncompressedMb) {
        this.store = store;
        this.uploadsDir = Path.of(uploads).toAbsolutePath().normalize();
        this.logsDir = Path.of(logs).toAbsolutePath().normalize();
        this.retentionJobs = retentionJobs;
        this.retentionDays = retentionDays;
        this.maxFiles = maxFiles;
        this.maxEntries = maxEntries;
        this.maxUncompressedBytes = maxUncompressedMb * 1024L * 1024L;
        try {
            Files.createDirectories(uploadsDir);
            Files.createDirectories(logsDir);
        } catch (IOException e) {
            throw new RuntimeException("cannot create data dirs: " + e.getMessage(), e);
        }
        cleanup();
    }

    /** Pre-flight validation of uploaded archives before a job is queued. */
    public void validateUpload(List<MultipartFile> files) {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("no files uploaded");
        }
        if (files.size() > maxFiles) {
            throw new IllegalArgumentException("too many files (limit " + maxFiles + ")");
        }
        for (MultipartFile f : files) {
            String n = f.getOriginalFilename();
            if (n == null || !n.toLowerCase().endsWith(".zip")) {
                throw new IllegalArgumentException("not a .zip file: " + n);
            }
            if (f.isEmpty()) {
                throw new IllegalArgumentException("empty file: " + n);
            }
            try {
                ZipProcessor.validate(f.getBytes(), maxEntries, maxUncompressedBytes);
            } catch (IOException e) {
                throw new IllegalArgumentException(n + ": " + e.getMessage());
            }
        }
    }

    public String submit(List<MultipartFile> files, String baseUrl, String username, String password,
                         boolean changeType, boolean removeDb) throws IOException {
        String id = UUID.randomUUID().toString();
        Path dir = uploadsDir.resolve(id);
        Files.createDirectories(dir);
        for (MultipartFile f : files) {
            String name = sanitize(f.getOriginalFilename());
            if (name == null || name.isBlank()) {
                name = "upload.zip";
            }
            f.transferTo(dir.resolve(name).toFile());
        }

        Job job = new Job();
        job.setId(id);
        job.setStatus("QUEUED");
        job.setBaseUrl(baseUrl);
        job.setUsername(username);
        job.setPassword(password);
        job.setChangeType(changeType);
        job.setRemoveDb(removeDb);
        job.setArchiveDir(dir.toString());
        job.setCreatedAt(JobStore.now());
        store.insert(job);

        active.put(id, job);
        executor.submit(() -> runJob(job));
        return id;
    }

    public String retry(String id) {
        Job old = store.get(id);
        if (old == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "job not found");
        }
        Path dir = Path.of(old.getArchiveDir() == null ? "" : old.getArchiveDir());
        if (!Files.isDirectory(dir)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "archives are not available");
        }

        String newId = UUID.randomUUID().toString();
        Job job = new Job();
        job.setId(newId);
        job.setStatus("QUEUED");
        job.setBaseUrl(old.getBaseUrl());
        job.setUsername(old.getUsername());
        job.setPassword(old.getPassword());
        job.setChangeType(old.isChangeType());
        job.setRemoveDb(old.isRemoveDb());
        job.setArchiveDir(old.getArchiveDir()); // reuse saved archives
        job.setCreatedAt(JobStore.now());
        store.insert(job);

        active.put(newId, job);
        executor.submit(() -> runJob(job));
        return newId;
    }

    private void runJob(Job job) {
        job.setStatus("RUNNING");
        job.setStartedAt(JobStore.now());
        store.update(job);

        SupersetClient client = new SupersetClient();
        try {
            log(job, "Logging in to " + job.getBaseUrl() + " ...");
            String token = client.login(job.getBaseUrl(), job.getUsername(), job.getPassword());
            log(job, "Logged in OK");

            String csrf = client.fetchCsrf(job.getBaseUrl(), token);
            log(job, "CSRF token OK");

            List<Path> files = listZips(Path.of(job.getArchiveDir()));
            if (files.isEmpty()) {
                log(job, "WARN: no ZIP archives found in the job folder");
            }
            for (Path f : files) {
                log(job, "--- " + f.getFileName() + " ---");
                byte[] zip = Files.readAllBytes(f);
                if (job.isChangeType() || job.isRemoveDb()) {
                    zip = ZipProcessor.process(zip, job.isChangeType(), job.isRemoveDb(),
                            maxEntries, maxUncompressedBytes);
                }
                client.importZip(job.getBaseUrl(), token, csrf, zip, job.isRemoveDb());
                log(job, "OK: " + f.getFileName());
            }
            job.setStatus("DONE");
        } catch (Exception e) {
            String msg = message(e);
            job.setStatus("ERROR");
            job.setError(msg);
            log(job, "ERROR: " + msg);
        } finally {
            job.setFinishedAt(JobStore.now());
            store.update(job);
            active.remove(job.getId());
            cleanup();
        }
    }

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        // Anything still queued/running did not finish — mark it interrupted.
        for (Job job : active.values()) {
            if ("QUEUED".equals(job.getStatus()) || "RUNNING".equals(job.getStatus())) {
                job.setStatus("INTERRUPTED");
                job.setFinishedAt(JobStore.now());
                try {
                    store.update(job);
                } catch (Exception ignored) {
                }
            }
        }
        active.clear();
    }

    private void log(Job job, String line) {
        job.appendLog(line);
        try {
            Files.writeString(
                    logsDir.resolve("job-" + job.getId() + ".log"),
                    line + "\n",
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // log file is best-effort
        }
    }

    public List<Map<String, Object>> listJobs(int limit) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Job j : store.list(limit)) {
            result.add(summary(j));
        }
        return result;
    }

    public Map<String, Object> getJob(String id, int since) {
        Job job = active.get(id);
        if (job == null) {
            job = store.get(id);
        }
        if (job == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "job not found");
        }
        Map<String, Object> m = summary(job);
        List<String> logCopy;
        synchronized (job) {
            logCopy = new ArrayList<>(job.getLog());
        }
        int from = Math.max(0, Math.min(since, logCopy.size()));
        m.put("log", new ArrayList<>(logCopy.subList(from, logCopy.size())));
        m.put("totalLines", logCopy.size());
        m.put("finished", isFinished(job.getStatus()));
        return m;
    }

    private Map<String, Object> summary(Job job) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", job.getId());
        m.put("status", job.getStatus());
        m.put("baseUrl", job.getBaseUrl());
        m.put("username", job.getUsername());
        m.put("changeType", job.isChangeType());
        m.put("removeDb", job.isRemoveDb());
        m.put("error", job.getError());
        m.put("createdAt", job.getCreatedAt());
        m.put("startedAt", job.getStartedAt());
        m.put("finishedAt", job.getFinishedAt());
        m.put("finished", isFinished(job.getStatus()));
        return m;
    }

    private boolean isFinished(String status) {
        return "DONE".equals(status) || "ERROR".equals(status) || "INTERRUPTED".equals(status);
    }

    private List<Path> listZips(Path dir) {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.toString().toLowerCase().endsWith(".zip"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private String sanitize(String name) {
        if (name == null) {
            return null;
        }
        return name.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private String message(Exception e) {
        String m = e.getMessage();
        return m != null && !m.isBlank() ? m : e.getClass().getSimpleName();
    }

    /**
     * Drop archives and log files of jobs older than the configured retention
     * window (or beyond the newest N). DB history rows are kept.
     */
    private void cleanup() {
        try {
            List<Job> jobs = store.list(10000);
            for (int i = 0; i < jobs.size(); i++) {
                Job j = jobs.get(i);
                boolean tooMany = i >= retentionJobs;
                boolean tooOld = olderThanDays(j, retentionDays);
                if (tooMany || tooOld) {
                    deleteDir(Path.of(j.getArchiveDir() == null ? "" : j.getArchiveDir()));
                    deleteFile(logsDir.resolve("job-" + j.getId() + ".log"));
                }
            }
        } catch (Exception ignored) {
            // cleanup is best-effort
        }
    }

    private boolean olderThanDays(Job job, int days) {
        try {
            java.time.LocalDateTime created = java.time.LocalDateTime.parse(
                    job.getCreatedAt(), java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            return created.isBefore(java.time.LocalDateTime.now().minusDays(days));
        } catch (Exception e) {
            return false;
        }
    }

    private void deleteDir(Path dir) {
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

    private void deleteFile(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
        }
    }
}
