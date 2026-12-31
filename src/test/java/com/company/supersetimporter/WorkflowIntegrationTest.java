package com.company.supersetimporter;

import com.company.supersetimporter.controller.ImporterController;
import com.company.supersetimporter.model.ArchivePreview;
import com.company.supersetimporter.model.CompareRequest;
import com.company.supersetimporter.model.ImportRequest;
import com.company.supersetimporter.model.Job;
import com.company.supersetimporter.service.ArchiveService;
import com.company.supersetimporter.service.CompareService;
import com.company.supersetimporter.service.ImportQueueService;
import com.company.supersetimporter.service.JobStore;
import com.company.supersetimporter.service.ProfileStore;
import com.company.supersetimporter.service.SecretCrypto;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowIntegrationTest {

    @TempDir
    Path tmp;

    @Test
    void previewCompareImportHistoryWithMockedSuperset() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            int status = 200;
            String body;
            if (path.equals("/api/v1/security/login") && method.equals("POST")) {
                body = "{\"access_token\":\"tok\"}";
            } else if (path.equals("/api/v1/security/csrf_token/")) {
                body = "{\"result\":\"csrf\"}";
            } else if (path.endsWith("/import/") && method.equals("POST")) {
                exchange.getRequestBody().readAllBytes();
                body = "{\"message\":\"OK\"}";
            } else if (path.startsWith("/api/v1/chart/")) {
                status = 404;
                body = "{}";
            } else {
                body = "{\"result\":[],\"ids\":[]}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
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
        ProfileStore profileStore = new ProfileStore(tmp.resolve("profiles.json").toString(), crypto);
        ImporterController controller = new ImporterController(
                profileStore, queue, archiveService, compareService);
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ArchivePreview preview = archiveService.storeAndPreview(List.of(
                    new MockMultipartFile("files", "dash.zip", "application/zip",
                            sampleZip()))).get(0);

            CompareRequest compareReq = new CompareRequest();
            compareReq.baseUrl = baseUrl;
            compareReq.username = "admin";
            compareReq.password = "secret";
            ImportRequest.ArchiveSpec spec = new ImportRequest.ArchiveSpec();
            spec.uploadId = preview.uploadId();
            spec.endpoint = "assets";
            spec.removeDb = false;
            spec.selection.dashboards = List.of("dash-1");
            compareReq.archives = List.of(spec);
            Map<String, Object> compareResult = controller.compare(compareReq);
            assertFalse(((List<?>) compareResult.get("results")).isEmpty());

            ImportRequest importReq = new ImportRequest();
            importReq.baseUrl = baseUrl;
            importReq.username = "admin";
            importReq.password = "secret";
            ImportRequest.ArchiveSpec importSpec = new ImportRequest.ArchiveSpec();
            importSpec.uploadId = preview.uploadId();
            importSpec.endpoint = "assets";
            importSpec.removeDb = false;
            importSpec.selection.dashboards = List.of("dash-1");
            importReq.archives = List.of(importSpec);
            ResponseEntity<Map<String, Object>> response = controller.importJob(importReq);
            assertEquals(202, response.getStatusCode().value());
            String jobId = (String) ((List<?>) response.getBody().get("jobIds")).get(0);

            Job job = waitForFinish(store, jobId);
            assertEquals("DONE", job.getStatus(), job.getError());
            assertEquals("My dash", job.getTargetName());
            assertEquals("ru", job.getLang());
            String ruLog = String.join("\n", job.getLog());
            assertTrue(ruLog.contains("Архивов к импорту: 1"), ruLog);
            assertFalse(ruLog.contains("Mode:"), ruLog);
            assertTrue(ruLog.contains("Режим: Assets (полная перезапись) | архив: dash.zip"), ruLog);
            assertTrue(ruLog.contains("Объект: My dash"), ruLog);
            assertTrue(ruLog.contains("Дашборд \"My dash\": новый — будет создан"), ruLog);
            assertTrue(ruLog.contains("Полная перезапись включённых сущностей"), ruLog);
            List<Map<String, Object>> history = controller.jobs(50);
            assertEquals(1, history.size());
            assertEquals("DONE", history.get(0).get("status"));
            assertEquals(true, history.get(0).get("archiveAvailable"));
            assertEquals(true, history.get(0).get("sourceAvailable"));

            ResponseEntity<Resource> archiveResp = controller.downloadArchive(jobId);
            assertEquals(200, archiveResp.getStatusCode().value());
            assertNotNull(archiveResp.getBody());
            assertTrue(archiveResp.getBody().contentLength() > 0);
            assertTrue(archiveResp.getHeaders().getContentDisposition().getFilename().endsWith(".zip"));

            ResponseEntity<Resource> sourceResp = controller.downloadSource(jobId);
            assertEquals(200, sourceResp.getStatusCode().value());
            assertNotNull(sourceResp.getBody());
            assertTrue(sourceResp.getBody().contentLength() > 0);

            ArchivePreview reused = controller.reuse(jobId);
            assertNotEquals(preview.uploadId(), reused.uploadId());
            assertEquals(preview.fileName(), reused.fileName());
            assertFalse(reused.dashboards().isEmpty());
        } finally {
            queue.shutdown();
            store.close();
            server.stop(0);
        }
    }

    @Test
    void englishImportRequestLocalizesLogsAndDescriptions() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            int status = 200;
            String body;
            if (path.equals("/api/v1/security/login") && method.equals("POST")) {
                body = "{\"access_token\":\"tok\"}";
            } else if (path.equals("/api/v1/security/csrf_token/")) {
                body = "{\"result\":\"csrf\"}";
            } else if (path.endsWith("/import/") && method.equals("POST")) {
                exchange.getRequestBody().readAllBytes();
                body = "{\"message\":\"OK\"}";
            } else if (path.startsWith("/api/v1/chart/")) {
                status = 404;
                body = "{}";
            } else {
                body = "{\"result\":[],\"ids\":[]}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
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
        ProfileStore profileStore = new ProfileStore(tmp.resolve("profiles.json").toString(), crypto);
        ImporterController controller = new ImporterController(
                profileStore, queue, archiveService, compareService);
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ArchivePreview preview = archiveService.storeAndPreview(List.of(
                    new MockMultipartFile("files", "dash.zip", "application/zip",
                            sampleZip()))).get(0);

            ImportRequest importReq = new ImportRequest();
            importReq.baseUrl = baseUrl;
            importReq.username = "admin";
            importReq.password = "secret";
            importReq.lang = "en";
            ImportRequest.ArchiveSpec importSpec = new ImportRequest.ArchiveSpec();
            importSpec.uploadId = preview.uploadId();
            importSpec.endpoint = "assets";
            importSpec.removeDb = false;
            importSpec.selection.dashboards = List.of("dash-1");
            importReq.archives = List.of(importSpec);
            ResponseEntity<Map<String, Object>> response = controller.importJob(importReq);
            assertEquals(202, response.getStatusCode().value());
            String jobId = (String) ((List<?>) response.getBody().get("jobIds")).get(0);

            Job job = waitForFinish(store, jobId);
            assertEquals("DONE", job.getStatus(), job.getError());
            assertEquals("en", job.getLang());
            assertEquals("en", controller.job(jobId, 0).get("lang"));
            String log = String.join("\n", job.getLog());
            assertTrue(log.contains("Archives to import: 1"), log);
            assertTrue(log.contains("Logging in to " + baseUrl + " ..."), log);
            assertTrue(log.contains("Login complete"), log);
            assertTrue(log.contains("CSRF token received"), log);
            assertTrue(log.contains("Mode: Assets (full overwrite) | archive: dash.zip"), log);
            assertTrue(log.contains("Target: My dash"), log);
            assertTrue(log.contains("Dashboard \"My dash\": new — will be created"), log);
            assertTrue(log.contains("Chart \"C1\": new — will be created"), log);
            assertTrue(log.contains("Dataset \"t1\": new — will be created"), log);
            assertTrue(log.contains("DB \"mydb\": new — will be created"), log);
            assertTrue(log.contains("Full overwrite of included entities"), log);
            assertTrue(log.contains("OK: dash.zip"), log);
            assertFalse(hasCyrillic(log), log);
        } finally {
            queue.shutdown();
            store.close();
            server.stop(0);
        }
    }

    private static boolean hasCyrillic(String text) {
        return text.codePoints().anyMatch(c -> c >= 0x0400 && c <= 0x04FF);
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
        throw new AssertionError("job did not finish in time");
    }

    private static byte[] sampleZip() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            put(z, "exp/metadata.yaml", "version: 1.0.0\ntype: Dashboard\ntimestamp: 'x'\n");
            put(z, "exp/databases/db.yaml", "database_name: mydb\nuuid: db-1\n");
            put(z, "exp/datasets/ds.yaml",
                    "table_name: t1\ncatalog: cat\nschema: null\nuuid: ds-1\ndatabase_uuid: db-1\n");
            put(z, "exp/charts/c1.yaml",
                    "slice_name: C1\nviz_type: table\nuuid: chart-1\ndataset_uuid: ds-1\n");
            put(z, "exp/dashboards/d.yaml",
                    "dashboard_title: My dash\nslug: my-dash\nuuid: dash-1\nposition:\n"
                            + "  CHART-1:\n    type: CHART\n    meta:\n      uuid: chart-1\n"
                            + "  ROOT_ID:\n    type: ROOT\n");
        }
        return bos.toByteArray();
    }

    private static void put(ZipOutputStream z, String name, String content) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(content.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }
}
