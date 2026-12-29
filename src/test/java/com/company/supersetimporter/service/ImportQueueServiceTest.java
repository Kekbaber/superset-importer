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

class ImportQueueServiceTest {

    @TempDir
    Path tmp;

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
    void retryCopiesOnlyFilteredZipNotSavedSourceSubfolder() throws Exception {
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
            assertFalse(Files.exists(newDir.resolve("source")),
                    "retry must not copy the saved original archive");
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
