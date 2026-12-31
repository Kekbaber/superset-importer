package com.company.supersetimporter.service;

import com.company.supersetimporter.model.Job;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ImportQueueServiceTest {

    @TempDir
    Path tmp;

    @Test
    void persistenceFailureAtJobStartFinishesJobAsErrorAndReleasesWorkerState() throws Exception {
        JobStore store = mock(JobStore.class);
        when(store.list(10000)).thenReturn(List.of());
        AtomicReference<Job> running = new AtomicReference<>();
        AtomicReference<Job> failed = new AtomicReference<>();
        doAnswer(invocation -> {
            Job job = invocation.getArgument(0);
            if ("RUNNING".equals(job.getStatus())) {
                running.set(job);
                throw new RuntimeException("database write failed");
            }
            if ("ERROR".equals(job.getStatus())) {
                failed.set(job);
            }
            return null;
        }).when(store).update(any(Job.class));

        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = new ImportQueueService(
                store, compareService,
                tmp.resolve("uploads").toString(), tmp.resolve("logs").toString(),
                50, 30, 2, 2);
        try {
            Path dir = tmp.resolve("startup-failure");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("a.zip"), "not-a-real-zip");
            String id = UUID.randomUUID().toString();
            queue.submit(id, dir.toString(), "a.zip", "test", "http://127.0.0.1:1",
                    "user", "pass", "assets", false, false, false, null);

            waitUntilInactive(queue, id);
            assertNotNull(running.get());
            assertEquals("ERROR", running.get().getStatus());
            assertNotNull(running.get().getFinishedAt());
            assertEquals(running.get(), failed.get());
        } finally {
            queue.shutdown();
        }
    }

    @Test
    void longSupersetErrorFinishesJobAndRemovesItFromActive() throws Exception {
        String longBody = "x".repeat(5000);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = longBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = new ImportQueueService(
                store, compareService,
                tmp.resolve("uploads").toString(), tmp.resolve("logs").toString(),
                50, 30, 2, 2);
        try {
            Path jobDir = tmp.resolve("job-archive");
            Files.createDirectories(jobDir);
            Files.writeString(jobDir.resolve("a.zip"), "not-a-real-zip");

            String id = queue.submit(UUID.randomUUID().toString(), jobDir.toString(),
                    "a.zip", "test", "http://127.0.0.1:" + server.getAddress().getPort(),
                    "user", "pass", "assets", false, false, false, null);

            Job job = waitForFinish(store, id);
            waitUntilInactive(queue, id);

            assertEquals("ERROR", job.getStatus());
            assertNotNull(job.getFinishedAt());
            assertNotNull(job.getError());
            assertTrue(job.getError().length() <= JobStore.MAX_ERROR_LENGTH,
                    "error is too long: " + job.getError().length());
            assertTrue(job.getError().contains("login failed (500)"), job.getError());
            // The body was bounded by SupersetClient.preview().
            assertTrue(job.getError().contains("...(truncated, 5000 chars)"), job.getError());
            assertFalse(activeJobs(queue).containsKey(id), "job must be removed from active");
        } finally {
            queue.shutdown();
            store.close();
            server.stop(0);
        }
    }

    @Test
    void emptyArchiveDirectoryFinishesJobAsError() throws Exception {
        Path jobDir = tmp.resolve("empty-job-archive");
        Files.createDirectories(jobDir);

        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = new ImportQueueService(
                store, compareService,
                tmp.resolve("uploads").toString(), tmp.resolve("logs").toString(),
                50, 30, 2, 2);
        try {
            String id = queue.submit(UUID.randomUUID().toString(), jobDir.toString(),
                    "a.zip", "test", "http://127.0.0.1:1",
                    "user", "pass", "assets", false, false, false, null);

            Job job = waitForFinish(store, id);
            waitUntilInactive(queue, id);

            assertEquals("ERROR", job.getStatus());
            assertNotNull(job.getFinishedAt());
            assertTrue(job.getError().contains("no ZIP archives found"), job.getError());
            assertFalse(activeJobs(queue).containsKey(id), "job must be removed from active");
        } finally {
            queue.shutdown();
            store.close();
        }
    }

    @Test
    void missingArchiveDirectoryFinishesJobAsError() throws Exception {
        Path jobDir = tmp.resolve("missing-job-archive");

        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = new ImportQueueService(
                store, compareService,
                tmp.resolve("uploads").toString(), tmp.resolve("logs").toString(),
                50, 30, 2, 2);
        try {
            String id = queue.submit(UUID.randomUUID().toString(), jobDir.toString(),
                    "a.zip", "test", "http://127.0.0.1:1",
                    "user", "pass", "assets", false, false, false, null);

            Job job = waitForFinish(store, id);
            waitUntilInactive(queue, id);

            assertEquals("ERROR", job.getStatus());
            assertNotNull(job.getFinishedAt());
            assertTrue(job.getError().contains("archive folder not found"), job.getError());
            assertFalse(activeJobs(queue).containsKey(id), "job must be removed from active");
        } finally {
            queue.shutdown();
            store.close();
        }
    }

    @Test
    void retryOfRunningJobReturnsConflict() {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = new ImportQueueService(
                store, compareService,
                tmp.resolve("uploads").toString(), tmp.resolve("logs").toString(),
                50, 30, 2, 2);
        try {
            Job job = new Job();
            job.setId(UUID.randomUUID().toString());
            job.setStatus("RUNNING");
            job.setEndpoint("assets");
            job.setCreatedAt(JobStore.now());
            store.update(job);

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> queue.retry(job.getId()));
            assertEquals(409, ex.getStatusCode().value());
        } finally {
            queue.shutdown();
            store.close();
        }
    }

    @Test
    void submitLocalizesLogsByLanguage() throws Exception {
        HttpServer server = mockSupersetServer();
        server.start();
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = new ImportQueueService(
                store, compareService,
                tmp.resolve("uploads").toString(), tmp.resolve("logs").toString(),
                50, 30, 2, 2);
        try {
            Path jobDir = tmp.resolve("lang-job");
            Files.createDirectories(jobDir);
            Files.writeString(jobDir.resolve("a.zip"), "not-a-real-zip");
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            String overrides = "{\"db-1\":{\"databaseUuid\":\"db-2\",\"catalog\":\"cat\",\"schema\":\"sch\"}}";

            String enId = UUID.randomUUID().toString();
            queue.submit(enId, jobDir.toString(), "a.zip", "My dash", baseUrl,
                    "user", "pass", "assets", true, false, false, null, overrides, "en");
            Job enJob = waitForFinish(store, enId);
            waitUntilInactive(queue, enId);
            assertEquals("DONE", enJob.getStatus(), enJob.getError());
            assertEquals("en", enJob.getLang());
            assertEquals("en", queue.getJob(enId, 0).get("lang"));
            String enLog = String.join("\n", enJob.getLog());
            assertTrue(enLog.contains("Archives to import: 1"), enLog);
            assertTrue(enLog.contains("Logging in to " + baseUrl + " ..."), enLog);
            assertTrue(enLog.contains("Login complete"), enLog);
            assertTrue(enLog.contains("CSRF token received"), enLog);
            assertTrue(enLog.contains("Mode: Assets (full overwrite) | archive: a.zip"), enLog);
            assertTrue(enLog.contains("Target: My dash"), enLog);
            assertTrue(enLog.contains("Dataset DB override: db-1 -> db-2 (catalog=cat, schema=sch)"), enLog);
            assertTrue(enLog.contains("DBs are not included (sparse) — they will not change"), enLog);
            assertTrue(enLog.contains("OK: a.zip"), enLog);
            assertFalse(hasCyrillic(enLog), enLog);

            String ruId = UUID.randomUUID().toString();
            queue.submit(ruId, jobDir.toString(), "a.zip", "My dash", baseUrl,
                    "user", "pass", "assets", true, false, false, null, overrides, null);
            Job ruJob = waitForFinish(store, ruId);
            waitUntilInactive(queue, ruId);
            assertEquals("DONE", ruJob.getStatus(), ruJob.getError());
            assertEquals("ru", ruJob.getLang());
            String ruLog = String.join("\n", ruJob.getLog());
            assertTrue(ruLog.contains("Архивов к импорту: 1"), ruLog);
            assertTrue(ruLog.contains("Вход выполнен"), ruLog);
            assertTrue(ruLog.contains("CSRF токен получен"), ruLog);
            assertTrue(ruLog.contains("Режим: Assets (полная перезапись) | архив: a.zip"), ruLog);
            assertTrue(ruLog.contains("Объект: My dash"), ruLog);
            assertTrue(ruLog.contains("Подмена БД датасетов: db-1 -> db-2 (catalog=cat, schema=sch)"), ruLog);
            assertTrue(ruLog.contains("БД не включены (sparse) — не изменятся"), ruLog);
            assertFalse(ruLog.contains("Archives to import:"), ruLog);
            assertFalse(ruLog.contains("Login complete"), ruLog);
        } finally {
            queue.shutdown();
            store.close();
            server.stop(0);
        }
    }

    @Test
    void normalizeLangOnlyAcceptsExactEnglish() {
        assertEquals("en", ImportQueueService.normalizeLang("en"));
        assertEquals("ru", ImportQueueService.normalizeLang("ru"));
        assertEquals("ru", ImportQueueService.normalizeLang(null));
        assertEquals("ru", ImportQueueService.normalizeLang(""));
        assertEquals("ru", ImportQueueService.normalizeLang("EN"));
        assertEquals("ru", ImportQueueService.normalizeLang("de"));
    }

    @Test
    void retryPreservesLanguageAndOldJobWithoutLangDefaultsToRussian() throws Exception {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = new ImportQueueService(
                store, compareService,
                tmp.resolve("uploads").toString(), tmp.resolve("logs").toString(),
                50, 30, 2, 2);
        try {
            String enNewId = retryFixture(queue, store, "en");
            Job enRetried = waitForFinish(store, enNewId);
            waitUntilInactive(queue, enNewId);
            assertEquals("en", enRetried.getLang());
            String enLog = String.join("\n", enRetried.getLog());
            assertTrue(enLog.contains("Archives to import: 1"), enLog);
            assertFalse(hasCyrillic(enLog), enLog);

            String oldNewId = retryFixture(queue, store, null);
            Job ruRetried = waitForFinish(store, oldNewId);
            waitUntilInactive(queue, oldNewId);
            assertEquals("ru", ruRetried.getLang());
            String ruLog = String.join("\n", ruRetried.getLog());
            assertTrue(ruLog.contains("Архивов к импорту: 1"), ruLog);
            assertFalse(ruLog.contains("Archives to import:"), ruLog);
            assertEquals("ru", queue.getJob(oldNewId, 0).get("lang"));
        } finally {
            queue.shutdown();
            store.close();
        }
    }

    private String retryFixture(ImportQueueService queue, JobStore store, String lang) throws Exception {
        String oldId = UUID.randomUUID().toString();
        Path oldDir = tmp.resolve("uploads").resolve(oldId);
        Files.createDirectories(oldDir);
        Files.writeString(oldDir.resolve("a.zip"), "not-a-real-zip");
        Job old = new Job();
        old.setId(oldId);
        old.setStatus("DONE");
        old.setEndpoint("assets");
        old.setLang(lang);
        old.setArchiveDir(oldDir.toString());
        old.setFileName("a.zip");
        old.setBaseUrl("http://127.0.0.1:1");
        old.setUsername("user");
        old.setPassword("pass");
        old.setCreatedAt(JobStore.now());
        store.insert(old);
        return queue.retry(oldId);
    }

    private static HttpServer mockSupersetServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body;
            if (path.equals("/api/v1/security/login")) {
                body = "{\"access_token\":\"tok\"}";
            } else if (path.equals("/api/v1/security/csrf_token/")) {
                body = "{\"result\":\"csrf\"}";
            } else if (path.equals("/api/v1/assets/import/")) {
                exchange.getRequestBody().readAllBytes();
                body = "{\"message\":\"OK\"}";
            } else {
                body = "{\"result\":[]}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        return server;
    }

    private static boolean hasCyrillic(String text) {
        return text.codePoints().anyMatch(c -> c >= 0x0400 && c <= 0x04FF);
    }

    @Test
    void rejectedSubmitMarksJobErrorAndClearsActive() throws Exception {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = new ImportQueueService(
                store, compareService,
                tmp.resolve("uploads").toString(), tmp.resolve("logs").toString(),
                50, 30, 2, 2);
        try {
            Path dir = tmp.resolve("rejected-job");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("a.zip"), "not-a-real-zip");
            queue.shutdown();

            String id = UUID.randomUUID().toString();
            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> queue.submit(id, dir.toString(), "a.zip", "test", "http://127.0.0.1:1",
                            "user", "pass", "assets", false, false, false, null));
            assertEquals(503, ex.getStatusCode().value());

            Job saved = store.get(id);
            assertNotNull(saved);
            assertEquals("ERROR", saved.getStatus());
            assertTrue(saved.getError().contains("shutting down"));
            assertNotNull(saved.getFinishedAt());
            assertFalse(activeJobs(queue).containsKey(id));
        } finally {
            queue.shutdown();
            store.close();
        }
    }

    @Test
    void rejectedRetryMarksNewJobErrorAndRemovesCopiedArchive() throws Exception {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = new ImportQueueService(
                store, compareService,
                tmp.resolve("uploads").toString(), tmp.resolve("logs").toString(),
                50, 30, 2, 2);
        try {
            String oldId = UUID.randomUUID().toString();
            Path oldDir = tmp.resolve("uploads").resolve(oldId);
            Files.createDirectories(oldDir);
            Files.writeString(oldDir.resolve("a.zip"), "not-a-real-zip");
            Job old = new Job();
            old.setId(oldId);
            old.setStatus("DONE");
            old.setEndpoint("assets");
            old.setArchiveDir(oldDir.toString());
            old.setFileName("a.zip");
            old.setBaseUrl("http://127.0.0.1:1");
            old.setUsername("user");
            old.setPassword("pass");
            old.setCreatedAt(JobStore.now());
            store.insert(old);
            queue.shutdown();

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> queue.retry(oldId));
            assertEquals(503, ex.getStatusCode().value());

            Job rejected = store.list(10).stream()
                    .filter(j -> !oldId.equals(j.getId()))
                    .findFirst().orElse(null);
            assertNotNull(rejected, "rejected retry job must be recorded");
            assertEquals("ERROR", rejected.getStatus());
            assertTrue(rejected.getError().contains("shutting down"));
            assertFalse(Files.exists(Path.of(rejected.getArchiveDir())),
                    "copied archive of a rejected retry must be cleaned up");
            assertFalse(activeJobs(queue).containsKey(rejected.getId()));
        } finally {
            queue.shutdown();
            store.close();
        }
    }

    @Test
    void retryCopiesFilteredZipAndSavedSourceSubfolder() throws Exception {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = new ImportQueueService(
                store, compareService,
                tmp.resolve("uploads").toString(), tmp.resolve("logs").toString(),
                50, 30, 2, 2);
        try {
            String oldId = UUID.randomUUID().toString();
            Path oldDir = tmp.resolve("uploads").resolve(oldId);
            Files.createDirectories(oldDir.resolve("source"));
            Files.writeString(oldDir.resolve("filtered.zip"), "not-a-real-zip");
            Files.writeString(oldDir.resolve("source").resolve("original.zip"), "original");

            Job old = new Job();
            old.setId(oldId);
            old.setStatus("DONE");
            old.setEndpoint("assets");
            old.setArchiveDir(oldDir.toString());
            old.setFileName("filtered.zip");
            old.setBaseUrl("http://127.0.0.1:1");
            old.setUsername("user");
            old.setPassword("pass");
            old.setCreatedAt(JobStore.now());
            store.insert(old);

            String newId = queue.retry(oldId);
            Job retried = store.get(newId);
            Path newDir = Path.of(retried.getArchiveDir());

            assertTrue(Files.exists(newDir.resolve("filtered.zip")));
            assertTrue(Files.exists(newDir.resolve("source").resolve("original.zip")),
                    "retry must copy the saved original archive");
            assertTrue(Files.exists(oldDir.resolve("source").resolve("original.zip")));
        } finally {
            queue.shutdown();
            store.close();
        }
    }

    @Test
    void pollingStatusDuringRunIsConsistent() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "fail".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = new ImportQueueService(
                store, compareService,
                tmp.resolve("uploads").toString(), tmp.resolve("logs").toString(),
                50, 30, 2, 2);
        try {
            Path jobDir = tmp.resolve("poll-job");
            Files.createDirectories(jobDir);
            Files.writeString(jobDir.resolve("a.zip"), "not-a-real-zip");
            String id = queue.submit(UUID.randomUUID().toString(), jobDir.toString(),
                    "a.zip", "test", "http://127.0.0.1:" + server.getAddress().getPort(),
                    "user", "pass", "assets", false, false, false, null);

            AtomicBoolean stop = new AtomicBoolean(false);
            AtomicReference<Throwable> error = new AtomicReference<>();
            List<String> seen = java.util.Collections.synchronizedList(new ArrayList<>());
            List<Thread> readers = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Thread t = new Thread(() -> {
                    try {
                        while (!stop.get()) {
                            Map<String, Object> job = queue.getJob(id, 0);
                            Object status = job.get("status");
                            if (status != null) {
                                seen.add(status.toString());
                            }
                        }
                    } catch (Throwable t1) {
                        error.compareAndSet(null, t1);
                    }
                });
                t.start();
                readers.add(t);
            }

            Job finished = waitForFinish(store, id);
            stop.set(true);
            for (Thread t : readers) {
                t.join(5_000);
            }
            assertNull(error.get(), () -> "polling failed: " + error.get());
            assertEquals("ERROR", finished.getStatus());
            assertFalse(seen.isEmpty());
        } finally {
            queue.shutdown();
            store.close();
            server.stop(0);
        }
    }

    private Job waitForFinish(JobStore store, String id) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        Job job = store.get(id);
        while (System.currentTimeMillis() < deadline) {
            job = store.get(id);
            if (job != null && ("DONE".equals(job.getStatus())
                    || "ERROR".equals(job.getStatus())
                    || "INTERRUPTED".equals(job.getStatus()))) {
                return job;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("job did not finish in time: "
                + (job == null ? "null" : job.getStatus()));
    }

    private void waitUntilInactive(ImportQueueService queue, String id) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (!activeJobs(queue).containsKey(id)) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("job is still in active map: " + id);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Job> activeJobs(ImportQueueService queue) throws Exception {
        Field field = ImportQueueService.class.getDeclaredField("active");
        field.setAccessible(true);
        return (ConcurrentHashMap<String, Job>) field.get(queue);
    }
}
