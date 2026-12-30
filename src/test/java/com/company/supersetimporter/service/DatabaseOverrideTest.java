package com.company.supersetimporter.service;

import com.company.supersetimporter.controller.ImporterController;
import com.company.supersetimporter.model.ArchivePreview;
import com.company.supersetimporter.model.ImportRequest;
import com.company.supersetimporter.model.Job;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseOverrideTest {

    @TempDir
    Path tmp;

    private static byte[] sampleZip() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            put(z, "exp/metadata.yaml", "version: 1.0.0\ntype: Dashboard\ntimestamp: 'x'\n");
            put(z, "exp/databases/db.yaml", "database_name: mydb\nuuid: db-1\n");
            put(z, "exp/datasets/ds.yaml",
                    "table_name: t1\ncatalog: cat\nschema: public\nuuid: ds-1\ndatabase_uuid: db-1\n");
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

    private static HttpServer mockServer(boolean datasetExists) throws Exception {
        return mockServer(datasetExists, null);
    }

    private static HttpServer mockServer(boolean datasetExists, String[] importBodyCapture) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String rawQuery = exchange.getRequestURI().getRawQuery();
            String query = rawQuery == null ? ""
                    : URLDecoder.decode(rawQuery, StandardCharsets.UTF_8);
            String method = exchange.getRequestMethod();
            int status = 200;
            String body;
            if (path.equals("/api/v1/security/login") && method.equals("POST")) {
                body = "{\"access_token\":\"tok\"}";
            } else if (path.endsWith("/import/") && method.equals("POST")) {
                byte[] received = exchange.getRequestBody().readAllBytes();
                if (importBodyCapture != null) {
                    importBodyCapture[0] = new String(received, StandardCharsets.ISO_8859_1);
                }
                body = "{\"message\":\"OK\"}";
            } else if (path.equals("/api/v1/database/") && query.contains("page_size")) {
                body = "{\"ids\":[1,2],\"result\":["
                        + "{\"id\":1,\"uuid\":\"db-target\",\"database_name\":\"Target DB\","
                        + "\"backend\":\"postgresql\",\"sqlalchemy_uri\":\"postgresql://u:secret@h/db\","
                        + "\"password\":\"secret\"},"
                        + "{\"id\":2,\"uuid\":\"db-other\",\"database_name\":\"Alpha DB\","
                        + "\"backend\":\"sqlite\"}]}";
            } else if (path.equals("/api/v1/database/") && query.contains("db-target")) {
                body = "{\"ids\":[1],\"result\":[]}";
            } else if (path.equals("/api/v1/database/")) {
                body = "{\"ids\":[],\"result\":[]}";
            } else if (path.equals("/api/v1/dataset/") && query.contains("ds-1")) {
                if (datasetExists) {
                    body = "{\"ids\":[5],\"result\":[]}";
                } else {
                    body = "{\"ids\":[],\"result\":[]}";
                }
            } else if (path.equals("/api/v1/dataset/5")) {
                body = "{\"result\":{\"id\":5,\"uuid\":\"ds-1\",\"catalog\":\"srv_cat\","
                        + "\"schema\":\"srv_schema\",\"database\":{\"uuid\":\"db-other\"}}}";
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
        return server;
    }

    @Test
    void listDatabasesReturnsOnlySafeFieldsSortedByName() throws Exception {
        HttpServer server = mockServer(false);
        try {
            ArchiveService archiveService = new ArchiveService(
                    tmp.resolve("uploads").toString(), 100, 1000, 500);
            CompareService compareService = new CompareService(archiveService, 2, 2, 4);
            List<Map<String, String>> dbs = compareService.listDatabases(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "admin", "secret");
            assertEquals(2, dbs.size());
            assertEquals("Alpha DB", dbs.get(0).get("name"));
            assertEquals("Target DB", dbs.get(1).get("name"));
            assertEquals("db-target", dbs.get(1).get("uuid"));
            assertEquals("postgresql", dbs.get(1).get("backend"));
            for (Map<String, String> db : dbs) {
                assertFalse(db.containsKey("sqlalchemy_uri"));
                assertFalse(db.containsKey("password"));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void explicitOverrideAppliesToNewDataset() throws Exception {
        HttpServer server = mockServer(false);
        try {
            ArchiveService archiveService = new ArchiveService(
                    tmp.resolve("uploads").toString(), 100, 1000, 500);
            ArchivePreview preview = archiveService.storeAndPreview(List.of(
                    new MockMultipartFile("files", "dash.zip", "application/zip", sampleZip()))).get(0);
            CompareService compareService = new CompareService(archiveService, 2, 2, 4);

            ImportRequest.ArchiveSpec spec = new ImportRequest.ArchiveSpec();
            spec.uploadId = preview.uploadId();
            spec.endpoint = "assets";
            spec.removeDb = true;
            spec.selection.datasets = List.of("ds-1");
            ImportRequest.DatabaseOverride ov = new ImportRequest.DatabaseOverride();
            ov.databaseUuid = "db-target";
            ov.catalog = "new_cat";
            ov.schema = "new_schema";
            spec.dbOverrides = new LinkedHashMap<>(Map.of("db-1", ov));

            Map<String, Map<String, ArchiveService.DatasetTarget>> remaps =
                    compareService.resolveDatasetRemaps(
                            "http://127.0.0.1:" + server.getAddress().getPort(),
                            "admin", "secret", List.of(spec));
            ArchiveService.DatasetTarget target = remaps.get(preview.uploadId()).get("ds-1");
            assertNotNull(target);
            assertEquals("db-target", target.databaseUuid());
            assertEquals("new_cat", target.catalog());
            assertEquals("new_schema", target.schema());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void explicitOverrideUsesTargetDefaultsWhenCatalogSchemaOmitted() throws Exception {
        HttpServer server = mockServer(false);
        try {
            ArchiveService archiveService = new ArchiveService(
                    tmp.resolve("uploads").toString(), 100, 1000, 500);
            ArchivePreview preview = archiveService.storeAndPreview(List.of(
                    new MockMultipartFile("files", "dash.zip", "application/zip", sampleZip()))).get(0);
            CompareService compareService = new CompareService(archiveService, 2, 2, 4);

            ImportRequest.ArchiveSpec spec = new ImportRequest.ArchiveSpec();
            spec.uploadId = preview.uploadId();
            spec.endpoint = "assets";
            spec.removeDb = true;
            spec.selection.datasets = List.of("ds-1");
            ImportRequest.DatabaseOverride ov = new ImportRequest.DatabaseOverride();
            ov.databaseUuid = "db-target";
            spec.dbOverrides = new LinkedHashMap<>(Map.of("db-1", ov));

            Map<String, Map<String, ArchiveService.DatasetTarget>> remaps =
                    compareService.resolveDatasetRemaps(
                            "http://127.0.0.1:" + server.getAddress().getPort(),
                            "admin", "secret", List.of(spec));
            ArchiveService.DatasetTarget target = remaps.get(preview.uploadId()).get("ds-1");
            assertNotNull(target);
            assertEquals("db-target", target.databaseUuid());
            assertNull(target.catalog());
            assertNull(target.schema());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void explicitOverrideWithoutCatalogSchemaClearsArchiveValuesInYaml() throws Exception {
        String[] capture = new String[1];
        HttpServer server = mockServer(false, capture);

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
            ArchivePreview preview = archiveService.storeAndPreview(List.of(
                    new MockMultipartFile("files", "dash.zip", "application/zip", sampleZip()))).get(0);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

            ImportRequest req = new ImportRequest();
            req.baseUrl = baseUrl;
            req.username = "admin";
            req.password = "secret";
            ImportRequest.ArchiveSpec spec = new ImportRequest.ArchiveSpec();
            spec.uploadId = preview.uploadId();
            spec.endpoint = "assets";
            spec.removeDb = false;
            spec.selection.dashboards = List.of("dash-1");
            ImportRequest.DatabaseOverride ov = new ImportRequest.DatabaseOverride();
            ov.databaseUuid = "db-target";
            spec.dbOverrides = new LinkedHashMap<>(Map.of("db-1", ov));
            req.archives = List.of(spec);

            ResponseEntity<Map<String, Object>> response = controller.importJob(req);
            assertEquals(202, response.getStatusCode().value());
            String jobId = (String) ((List<?>) response.getBody().get("jobIds")).get(0);
            Job job = waitForFinish(store, jobId);
            assertEquals("DONE", job.getStatus(), job.getError());

            ResponseEntity<Resource> zipResp = controller.downloadArchive(jobId);
            assertEquals(200, zipResp.getStatusCode().value());
            String datasetYaml = null;
            try (ZipInputStream zin = new ZipInputStream(zipResp.getBody().getInputStream())) {
                ZipEntry e;
                while ((e = zin.getNextEntry()) != null) {
                    if (e.getName().endsWith("datasets/ds.yaml")) {
                        datasetYaml = new String(zin.readAllBytes(), StandardCharsets.UTF_8);
                    }
                }
            }
            assertNotNull(datasetYaml);
            assertTrue(datasetYaml.contains("database_uuid: db-target"), datasetYaml);
            assertTrue(datasetYaml.contains("catalog: null"), datasetYaml);
            assertTrue(datasetYaml.contains("schema: null"), datasetYaml);
            assertFalse(datasetYaml.contains("catalog: cat"), datasetYaml);
            assertFalse(datasetYaml.contains("schema: public"), datasetYaml);
        } finally {
            queue.shutdown();
            store.close();
            server.stop(0);
        }
    }

    @Test
    void explicitOverrideMissingTargetDatabaseFails() throws Exception {
        HttpServer server = mockServer(false);
        try {
            ArchiveService archiveService = new ArchiveService(
                    tmp.resolve("uploads").toString(), 100, 1000, 500);
            ArchivePreview preview = archiveService.storeAndPreview(List.of(
                    new MockMultipartFile("files", "dash.zip", "application/zip", sampleZip()))).get(0);
            CompareService compareService = new CompareService(archiveService, 2, 2, 4);

            ImportRequest.ArchiveSpec spec = new ImportRequest.ArchiveSpec();
            spec.uploadId = preview.uploadId();
            spec.endpoint = "assets";
            spec.removeDb = true;
            spec.selection.datasets = List.of("ds-1");
            ImportRequest.DatabaseOverride ov = new ImportRequest.DatabaseOverride();
            ov.databaseUuid = "missing-db";
            spec.dbOverrides = new LinkedHashMap<>(Map.of("db-1", ov));

            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                    compareService.resolveDatasetRemaps(
                            "http://127.0.0.1:" + server.getAddress().getPort(),
                            "admin", "secret", List.of(spec)));
            assertTrue(ex.getMessage().contains("missing-db"), ex.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void explicitOverrideForcesSparseAndRewritesArchive() throws Exception {
        String[] capture = new String[1];
        HttpServer server = mockServer(false, capture);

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
            ArchivePreview preview = archiveService.storeAndPreview(List.of(
                    new MockMultipartFile("files", "dash.zip", "application/zip", sampleZip()))).get(0);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

            ImportRequest req = new ImportRequest();
            req.baseUrl = baseUrl;
            req.username = "admin";
            req.password = "secret";
            ImportRequest.ArchiveSpec spec = new ImportRequest.ArchiveSpec();
            spec.uploadId = preview.uploadId();
            spec.endpoint = "assets";
            spec.removeDb = false; // override must still force sparse
            spec.selection.dashboards = List.of("dash-1");
            ImportRequest.DatabaseOverride ov = new ImportRequest.DatabaseOverride();
            ov.databaseUuid = "db-target";
            ov.catalog = "new_cat";
            ov.schema = "new_schema";
            spec.dbOverrides = new LinkedHashMap<>(Map.of("db-1", ov));
            req.archives = List.of(spec);

            ResponseEntity<Map<String, Object>> response = controller.importJob(req);
            assertEquals(202, response.getStatusCode().value());
            String jobId = (String) ((List<?>) response.getBody().get("jobIds")).get(0);
            Job job = waitForFinish(store, jobId);
            assertEquals("DONE", job.getStatus(), job.getError());
            assertTrue(job.isRemoveDb());
            assertTrue(job.getLog().stream().anyMatch(l -> l.contains("Подмена БД датасетов: db-1 -> db-target")),
                    String.join("\n", job.getLog()));
            assertNotNull(capture[0]);
            assertTrue(capture[0].contains("name=\"sparse\""), "sparse field must be sent");

            ResponseEntity<Resource> zipResp = controller.downloadArchive(jobId);
            assertEquals(200, zipResp.getStatusCode().value());
            List<String> names = new ArrayList<>();
            String datasetYaml = null;
            try (ZipInputStream zin = new ZipInputStream(zipResp.getBody().getInputStream())) {
                ZipEntry e;
                while ((e = zin.getNextEntry()) != null) {
                    names.add(e.getName());
                    if (e.getName().endsWith("datasets/ds.yaml")) {
                        datasetYaml = new String(zin.readAllBytes(), StandardCharsets.UTF_8);
                    }
                }
            }
            assertTrue(names.stream().anyMatch(n -> n.endsWith("datasets/ds.yaml")), names.toString());
            assertTrue(names.stream().noneMatch(n -> n.contains("databases/")), names.toString());
            assertNotNull(datasetYaml);
            assertTrue(datasetYaml.contains("database_uuid: db-target"), datasetYaml);
            assertTrue(datasetYaml.contains("catalog: new_cat"), datasetYaml);
            assertTrue(datasetYaml.contains("schema: new_schema"), datasetYaml);
        } finally {
            queue.shutdown();
            store.close();
            server.stop(0);
        }
    }

    private static Job waitForFinish(JobStore store, String id) throws InterruptedException {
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

    @Test
    void explicitOverrideRejectsMovingExistingDatasetToAnotherDatabase() throws Exception {
        HttpServer server = mockServer(true);
        try {
            ArchiveService archiveService = new ArchiveService(
                    tmp.resolve("uploads").toString(), 100, 1000, 500);
            ArchivePreview preview = archiveService.storeAndPreview(List.of(
                    new MockMultipartFile("files", "dash.zip", "application/zip", sampleZip()))).get(0);
            CompareService compareService = new CompareService(archiveService, 2, 2, 4);

            ImportRequest.ArchiveSpec spec = new ImportRequest.ArchiveSpec();
            spec.uploadId = preview.uploadId();
            spec.endpoint = "assets";
            spec.removeDb = true;
            spec.selection.datasets = List.of("ds-1");
            ImportRequest.DatabaseOverride ov = new ImportRequest.DatabaseOverride();
            ov.databaseUuid = "db-target";
            spec.dbOverrides = new LinkedHashMap<>(Map.of("db-1", ov));

            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                    compareService.resolveDatasetRemaps(
                            "http://127.0.0.1:" + server.getAddress().getPort(),
                            "admin", "secret", List.of(spec)));
            assertTrue(ex.getMessage().contains("moving an existing dataset"), ex.getMessage());
        } finally {
            server.stop(0);
        }
    }
}
