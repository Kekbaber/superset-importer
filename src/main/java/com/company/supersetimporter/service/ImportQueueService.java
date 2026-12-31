package com.company.supersetimporter.service;

import com.company.supersetimporter.model.Job;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * Sequential import queue: one job at a time (FIFO). Each job is persisted to
 * H2 (history), its filtered archive is kept under {@code uploads/{jobId}/},
 * and a copy of the log is written to {@code logs/}.
 */
@Service
public class ImportQueueService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ImportQueueService.class);
    private static final int MAX_LOG_LINE_LENGTH = 4000;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JobStore store;
    private final CompareService compareService;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ConcurrentHashMap<String, Job> active = new ConcurrentHashMap<>();

    private final Path uploadsDir;
    private final Path logsDir;
    private final int retentionJobs;
    private final int retentionDays;
    private final java.time.Duration httpConnectTimeout;
    private final java.time.Duration httpRequestTimeout;

    public ImportQueueService(
            JobStore store,
            CompareService compareService,
            @Value("${importer.uploads-dir:./data/uploads}") String uploads,
            @Value("${importer.logs-dir:./data/logs}") String logs,
            @Value("${importer.retention-jobs:50}") int retentionJobs,
            @Value("${importer.retention-days:30}") int retentionDays,
            @Value("${importer.http-connect-timeout-seconds:20}") int httpConnectTimeoutSeconds,
            @Value("${importer.http-timeout-seconds:300}") int httpRequestTimeoutSeconds) {
        this.store = store;
        this.compareService = compareService;
        this.uploadsDir = Path.of(uploads).toAbsolutePath().normalize();
        this.logsDir = Path.of(logs).toAbsolutePath().normalize();
        this.retentionJobs = retentionJobs;
        this.retentionDays = retentionDays;
        this.httpConnectTimeout = java.time.Duration.ofSeconds(Math.max(1, httpConnectTimeoutSeconds));
        this.httpRequestTimeout = java.time.Duration.ofSeconds(Math.max(1, httpRequestTimeoutSeconds));
        try {
            Files.createDirectories(uploadsDir);
            Files.createDirectories(logsDir);
        } catch (IOException e) {
            throw new RuntimeException("cannot create data dirs: " + e.getMessage(), e);
        }
        cleanup();
    }

    /** Only {@code "en"} selects English; everything else (including null) defaults to Russian. */
    public static String normalizeLang(String lang) {
        return "en".equals(lang) ? "en" : "ru";
    }

    public String submit(String id, String archiveDir, String fileName, String targetName, String baseUrl,
                         String username, String password,
                         String endpoint, boolean removeDb, boolean syncColumns, boolean syncMetrics,
                         String selectionJson) {
        return submit(id, archiveDir, fileName, targetName, baseUrl, username, password,
                endpoint, removeDb, syncColumns, syncMetrics, selectionJson, null, "ru");
    }

    public String submit(String id, String archiveDir, String fileName, String targetName, String baseUrl,
                         String username, String password,
                         String endpoint, boolean removeDb, boolean syncColumns, boolean syncMetrics,
                         String selectionJson, String dbOverridesJson) {
        return submit(id, archiveDir, fileName, targetName, baseUrl, username, password,
                endpoint, removeDb, syncColumns, syncMetrics, selectionJson, dbOverridesJson, "ru");
    }

    public String submit(String id, String archiveDir, String fileName, String targetName, String baseUrl,
                         String username, String password,
                         String endpoint, boolean removeDb, boolean syncColumns, boolean syncMetrics,
                         String selectionJson, String dbOverridesJson, String lang) {
        Job job = new Job();
        job.setId(id);
        job.setStatus("QUEUED");
        job.setBaseUrl(baseUrl);
        job.setUsername(username);
        job.setPassword(password);
        job.setArchiveDir(archiveDir);
        job.setFileName(fileName);
        job.setTargetName(targetName);
        job.setEndpoint(endpoint);
        job.setLang(normalizeLang(lang));
        job.setRemoveDb(removeDb);
        job.setSyncColumns(syncColumns);
        job.setSyncMetrics(syncMetrics);
        job.setSelectionJson(selectionJson);
        job.setDbOverridesJson(dbOverridesJson);
        job.setCreatedAt(JobStore.now());
        store.insert(job);
        startJob(job);
        return id;
    }

    private void startJob(Job job) {
        active.put(job.getId(), job);
        try {
            executor.submit(() -> runJob(job));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            active.remove(job.getId(), job);
            job.setStatus("ERROR");
            job.setError("job queue is shutting down");
            job.setFinishedAt(JobStore.now());
            try {
                store.update(job);
            } catch (Exception persistError) {
                LOGGER.warn("cannot persist rejected job {}: {}",
                        job.getId(), persistError.toString());
            }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "job queue is shutting down");
        }
    }

    public String retry(String id) {
        Job old = store.get(id);
        if (old == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "job not found");
        }
        if (active.containsKey(id) || !isFinished(old.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "job is still active (" + old.getStatus() + ")");
        }
        Path dir = jobDir(old);
        if (dir == null || !Files.isDirectory(dir)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "archives are not available");
        }

        String newId = UUID.randomUUID().toString();
        Path newDir = uploadsDir.resolve(newId);
        int copied = 0;
        try {
            Files.createDirectories(newDir);
            try (Stream<Path> s = Files.list(dir)) {
                for (Path f : s.filter(p -> p.toString().toLowerCase().endsWith(".zip")).toList()) {
                    Files.copy(f, newDir.resolve(f.getFileName()),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    copied++;
                }
            }
            // Keep the original archive too, so retried jobs still offer
            // "download original" and "reuse with different settings".
            Path oldSource = dir.resolve("source");
            if (Files.isDirectory(oldSource)) {
                List<Path> sourceZips;
                try (Stream<Path> s = Files.list(oldSource)) {
                    sourceZips = s.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".zip"))
                            .toList();
                }
                if (!sourceZips.isEmpty()) {
                    Path newSource = newDir.resolve("source");
                    Files.createDirectories(newSource);
                    for (Path f : sourceZips) {
                        Files.copy(f, newSource.resolve(f.getFileName()),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        } catch (IOException e) {
            deleteDir(newDir);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "cannot copy archives: "
                            + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        if (copied == 0) {
            deleteDir(newDir);
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "archives are not available");
        }

        Job job = new Job();
        job.setId(newId);
        job.setStatus("QUEUED");
        job.setBaseUrl(old.getBaseUrl());
        job.setUsername(old.getUsername());
        job.setPassword(old.getPassword());
        job.setArchiveDir(newDir.toString()); // own copy: safe from cleanup of the old job
        job.setFileName(old.getFileName());
        job.setTargetName(old.getTargetName());
        job.setEndpoint(old.getEndpoint());
        job.setLang(normalizeLang(old.getLang()));
        job.setRemoveDb(old.isRemoveDb());
        job.setSyncColumns(old.isSyncColumns());
        job.setSyncMetrics(old.isSyncMetrics());
        job.setSelectionJson(old.getSelectionJson());
        job.setDbOverridesJson(old.getDbOverridesJson());
        job.setCreatedAt(JobStore.now());
        store.insert(job);
        try {
            startJob(job);
        } catch (RuntimeException e) {
            deleteDir(newDir);
            throw e;
        }
        return newId;
    }

    private void runJob(Job job) {
        try {
            job.setStatus("RUNNING");
            job.setStartedAt(JobStore.now());
            store.update(job);

            SupersetClient client = new SupersetClient(httpConnectTimeout, httpRequestTimeout);
            boolean en = isEnglish(job);
            List<Path> files = requireZips(job);
            log(job, tr(en, "Архивов к импорту: ", "Archives to import: ") + files.size());

            log(job, tr(en, "Вход в ", "Logging in to ") + job.getBaseUrl() + " ...");
            String token = client.login(job.getBaseUrl(), job.getUsername(), job.getPassword());
            log(job, tr(en, "Вход выполнен", "Login complete"));

            String csrf = client.fetchCsrf(job.getBaseUrl(), token);
            log(job, tr(en, "CSRF токен получен", "CSRF token received"));

            String endpoint = job.getEndpoint() == null ? "assets" : job.getEndpoint();
            log(job, tr(en, "Режим: ", "Mode: ") + endpointDescription(endpoint, en)
                    + (job.getFileName() != null
                    ? tr(en, " | архив: ", " | archive: ") + job.getFileName() : ""));
            if (job.getTargetName() != null && !job.getTargetName().isBlank()) {
                log(job, tr(en, "Объект: ", "Target: ") + job.getTargetName());
            }
            logDbOverrides(job, en);

            for (Path f : files) {
                logImportPlan(job, client, job.getBaseUrl(), token, f, endpoint, en);
                log(job, "--- " + f.getFileName() + " ---");
                client.importArchive(job.getBaseUrl(), token, csrf, f, endpoint,
                        job.isRemoveDb(), job.isSyncColumns(), job.isSyncMetrics());
                log(job, "OK: " + f.getFileName());
            }
            job.setStatus("DONE");
        } catch (Exception e) {
            String msg = JobStore.truncate(message(e), JobStore.MAX_ERROR_LENGTH);
            job.setStatus("ERROR");
            job.setError(msg);
            log(job, tr(isEnglish(job), "ОШИБКА: ", "ERROR: ") + msg);
        } finally {
            job.setFinishedAt(JobStore.now());
            // Each step is isolated: a DB error must not leave the job stuck in
            // `active` or skip retention cleanup (and vice versa).
            try {
                store.update(job);
            } catch (Exception e) {
                LOGGER.warn("cannot persist final state of job {}: {}", job.getId(), e.toString());
            }
            try {
                active.remove(job.getId());
            } catch (Exception e) {
                LOGGER.warn("cannot remove job {} from active: {}", job.getId(), e.toString());
            }
            try {
                cleanup();
            } catch (Exception e) {
                LOGGER.warn("cleanup failed after job {}: {}", job.getId(), e.toString());
            }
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
        String safeLine = JobStore.truncate(line, MAX_LOG_LINE_LENGTH);
        job.appendLog(safeLine);
        try {
            Files.writeString(
                    logsDir.resolve("job-" + job.getId() + ".log"),
                    safeLine + "\n",
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // log file is best-effort
        }
    }

    /** Filtered ZIP that was (or will be) sent to Superset for this job. */
    public Path jobArchive(String id) {
        Job job = requireJob(id);
        Path zip = jobArchiveZip(job);
        if (zip == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "archives are not available");
        }
        return zip;
    }

    /** Original uploaded ZIP saved for this job, if available. */
    public Path jobSource(String id) {
        Job job = requireJob(id);
        Path zip = jobSourceZip(job);
        if (zip == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "original archive is not available");
        }
        return zip;
    }

    private Job requireJob(String id) {
        Job job = store.get(id);
        if (job == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "job not found");
        }
        return job;
    }

    /**
     * Resolve the archive folder of a job against the current uploads directory.
     * Job folders are named after the job UUID, so after the data directory is
     * moved to another path/computer the old absolute path from H2 may no longer
     * exist; in that case fall back to {@code uploadsDir/<jobId>}. Paths outside
     * the current uploads directory are never trusted.
     */
    private Path jobDir(Job job) {
        if (job == null) {
            return null;
        }
        // Primary: folder named after the job id inside the current uploads dir.
        Path byId = jobDirById(job.getId());
        if (byId != null && Files.isDirectory(byId)) {
            return byId;
        }
        // Backwards compatibility: stored path, but only if it is still inside
        // the current uploads dir (prevents reading arbitrary paths from an old DB).
        Path stored = storedArchiveDir(job);
        if (stored != null && isWithinUploads(stored) && Files.isDirectory(stored)) {
            return stored;
        }
        return null;
    }

    private Path storedArchiveDir(Job job) {
        String archiveDir = job.getArchiveDir();
        if (archiveDir == null || archiveDir.isBlank()) {
            return null;
        }
        try {
            return Path.of(archiveDir).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private Path jobDirById(String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return null;
        }
        try {
            Path dir = uploadsDir.resolve(jobId).toAbsolutePath().normalize();
            return isWithinUploads(dir) ? dir : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private boolean isWithinUploads(Path dir) {
        return dir != null
                && dir.toAbsolutePath().normalize().startsWith(uploadsDir)
                && !dir.toAbsolutePath().normalize().equals(uploadsDir);
    }

    private static Path findTopLevelZip(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".zip"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private Path jobArchiveZip(Job job) {
        return findTopLevelZip(jobDir(job));
    }

    private Path jobSourceZip(Job job) {
        Path dir = jobDir(job);
        if (dir == null) {
            return null;
        }
        return findTopLevelZip(dir.resolve("source"));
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
        m.put("fileName", job.getFileName());
        m.put("targetName", job.getTargetName());
        m.put("endpoint", job.getEndpoint() == null ? "assets" : job.getEndpoint());
        m.put("lang", normalizeLang(job.getLang()));
        m.put("removeDb", job.isRemoveDb());
        m.put("syncColumns", job.isSyncColumns());
        m.put("syncMetrics", job.isSyncMetrics());
        m.put("error", job.getError());
        m.put("createdAt", job.getCreatedAt());
        m.put("startedAt", job.getStartedAt());
        m.put("finishedAt", job.getFinishedAt());
        m.put("finished", isFinished(job.getStatus()));
        m.put("archiveAvailable", jobArchiveZip(job) != null);
        m.put("sourceAvailable", jobSourceZip(job) != null);
        return m;
    }

    private boolean isFinished(String status) {
        return "DONE".equals(status) || "ERROR".equals(status) || "INTERRUPTED".equals(status);
    }

    private List<Path> requireZips(Job job) {
        Path dir = jobDir(job);
        if (dir == null && active.containsKey(job.getId())) {
            // A freshly submitted job may point to a folder outside uploadsDir in
            // tests/embedded usage; keep supporting that for the live queue only.
            dir = storedArchiveDir(job);
        }
        if (dir == null) {
            String archiveDir = job.getArchiveDir();
            if (archiveDir == null || archiveDir.isBlank()) {
                throw new IllegalStateException("job archive folder is not set");
            }
            throw new IllegalStateException("job archive folder not found: " + archiveDir);
        }
        if (!Files.isDirectory(dir)) {
            throw new IllegalStateException("job archive folder not found: " + dir);
        }
        try (Stream<Path> s = Files.list(dir)) {
            List<Path> files = s.filter(p -> p.toString().toLowerCase().endsWith(".zip"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            if (files.isEmpty()) {
                throw new IllegalStateException("no ZIP archives found in the job folder: " + dir);
            }
            return files;
        } catch (IOException e) {
            throw new IllegalStateException("cannot read job archive folder: " + dir + " ("
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + ")", e);
        }
    }

    private String message(Exception e) {
        String m = e.getMessage();
        return m != null && !m.isBlank() ? m : e.getClass().getSimpleName();
    }

    private static boolean isEnglish(Job job) {
        return "en".equals(normalizeLang(job.getLang()));
    }

    private static String tr(boolean en, String ru, String enText) {
        return en ? enText : ru;
    }

    private void logImportPlan(Job job, SupersetClient client, String baseUrl, String token,
                               Path zip, String endpoint, boolean en) {
        try {
            List<Map<String, Object>> results = compareService.compareZip(client, baseUrl, token, zip, endpoint);
            for (Map<String, Object> r : results) {
                String kind = String.valueOf(r.get("kind"));
                String label = switch (kind) {
                    case "dashboard" -> tr(en, "Дашборд", "Dashboard");
                    case "chart" -> tr(en, "Чарт", "Chart");
                    case "dataset" -> tr(en, "Датасет", "Dataset");
                    case "database" -> tr(en, "БД", "DB");
                    default -> kind;
                };
                Object nameObj = r.get("name");
                String name = nameObj == null || String.valueOf(nameObj).isBlank()
                        ? String.valueOf(r.get("uuid")) : String.valueOf(nameObj);
                String status = String.valueOf(r.get("status"));
                String details = "";
                if (r.get("details") instanceof List<?> list && !list.isEmpty()) {
                    details = " (" + String.join(", ",
                            list.stream().map(String::valueOf).toList()) + ")";
                }
                String statusText = switch (status) {
                    case "NEW" -> tr(en, "новый — будет создан", "new — will be created");
                    case "SAME" -> tr(en, "без изменений", "unchanged");
                    case "CHANGED" -> tr(en, "будет изменён", "will be changed") + details;
                    default -> status;
                };
                log(job, label + " \"" + name + "\": " + statusText);
            }
            log(job, endpointScopeNote(endpoint, job.isRemoveDb(), en));
        } catch (Exception e) {
            log(job, tr(en, "WARN: сравнение перед импортом не выполнено: ",
                    "WARN: pre-import comparison failed: ") + message(e));
        }
    }

    private void logDbOverrides(Job job, boolean en) {
        String json = job.getDbOverridesJson();
        if (json == null || json.isBlank()) {
            return;
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root != null && root.isObject()) {
                root.fields().forEachRemaining(entry -> {
                    JsonNode value = entry.getValue();
                    String target = value != null && value.hasNonNull("databaseUuid")
                            ? value.get("databaseUuid").asText() : "?";
                    String catalog = value != null && value.hasNonNull("catalog")
                            ? value.get("catalog").asText() : null;
                    String schema = value != null && value.hasNonNull("schema")
                            ? value.get("schema").asText() : null;
                    String suffix = "";
                    if ((catalog != null && !catalog.isBlank())
                            || (schema != null && !schema.isBlank())) {
                        suffix = " (catalog=" + (catalog == null ? "" : catalog)
                                + ", schema=" + (schema == null ? "" : schema) + ")";
                    }
                    log(job, tr(en, "Подмена БД датасетов: ", "Dataset DB override: ")
                            + entry.getKey() + " -> " + target + suffix);
                });
                return;
            }
        } catch (Exception ignored) {
            // fall through to raw log line
        }
        log(job, tr(en, "Подмена БД датасетов: ", "Dataset DB override: ") + json);
    }

    private static String endpointDescription(String endpoint, boolean en) {
        return switch (endpoint) {
            case "dashboard_only" -> tr(en, "Только дашборд (layout)", "Dashboard only (layout)");
            case "dashboard" -> tr(en, "Только дашборды", "Dashboards only");
            case "chart" -> tr(en, "Только чарты", "Charts only");
            case "dataset" -> tr(en, "Только датасеты", "Datasets only");
            case "database" -> tr(en, "Только БД", "DB only");
            default -> tr(en, "Assets (полная перезапись)", "Assets (full overwrite)");
        };
    }

    private static String endpointScopeNote(String endpoint, boolean removeDb, boolean en) {
        return switch (endpoint) {
            case "dashboard_only" -> tr(en,
                    "Чарты, датасеты и БД не включены в импорт — не изменятся",
                    "Charts, datasets, and DBs are not included in the import — they will not change");
            case "dashboard" -> tr(en,
                    "Чарты, датасеты и БД включены только как зависимости — существующие не перезаписываются",
                    "Charts, datasets, and DBs are included only as dependencies — existing ones are not overwritten");
            case "chart" -> tr(en,
                    "Датасеты и БД включены только как зависимости — не перезаписываются",
                    "Datasets and DBs are included only as dependencies — they are not overwritten");
            case "dataset" -> tr(en,
                    "БД включена только как зависимость — не перезаписывается",
                    "DB is included only as a dependency — it is not overwritten");
            case "database" -> tr(en,
                    "Импортируются только подключения БД",
                    "Only DB connections are imported");
            default -> removeDb
                    ? tr(en, "БД не включены (sparse) — не изменятся",
                    "DBs are not included (sparse) — they will not change")
                    : tr(en, "Полная перезапись включённых сущностей",
                    "Full overwrite of included entities");
        };
    }

    /**
     * Drop archives and log files of jobs older than the configured retention
     * window (or beyond the newest N). DB history rows are kept. Orphaned preview
     * uploads (never imported) older than the retention window are also removed.
     */
    private void cleanup() {
        try {
            List<Job> jobs = store.list(10000);
            Set<Path> usedDirs = new HashSet<>();
            for (int i = 0; i < jobs.size(); i++) {
                Job j = jobs.get(i);
                Path byId = jobDirById(j.getId());
                if (byId != null) {
                    // Protect the portable folder name even if the stored old path differs.
                    usedDirs.add(byId);
                }
                Path dir = jobDir(j);
                if (dir != null && isWithinUploads(dir)) {
                    usedDirs.add(dir);
                }
                boolean tooMany = i >= retentionJobs;
                boolean tooOld = olderThanDays(j, retentionDays);
                if (tooMany || tooOld) {
                    // Only ever delete folders inside the current uploads dir.
                    if (dir != null && isWithinUploads(dir)) {
                        deleteDir(dir);
                    }
                    deleteFile(logsDir.resolve("job-" + j.getId() + ".log"));
                }
            }
            // Remove orphan upload dirs (previewed but never turned into a job).
            try (Stream<Path> s = Files.list(uploadsDir)) {
                for (Path dir : s.filter(Files::isDirectory).toList()) {
                    Path norm = dir.toAbsolutePath().normalize();
                    if (usedDirs.contains(norm)) {
                        continue;
                    }
                    long ageMs = System.currentTimeMillis() - Files.getLastModifiedTime(dir).toMillis();
                    if (ageMs > retentionDays * 24L * 3600L * 1000L) {
                        deleteDir(dir);
                    }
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
        if (dir == null || dir.toString().isBlank() || !Files.exists(dir)) {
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

    private void deleteFile(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
        }
    }
}
