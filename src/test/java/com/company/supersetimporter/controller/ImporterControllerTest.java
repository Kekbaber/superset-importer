package com.company.supersetimporter.controller;

import com.company.supersetimporter.model.ArchivePreview;
import com.company.supersetimporter.model.CompareRequest;
import com.company.supersetimporter.model.ImportRequest;
import com.company.supersetimporter.model.Profile;
import com.company.supersetimporter.service.ArchiveService;
import com.company.supersetimporter.service.CompareService;
import com.company.supersetimporter.service.ImportQueueService;
import com.company.supersetimporter.service.ProfileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ImporterControllerTest {

    @TempDir
    Path tmp;

    @Test
    void invalidSecondArchiveDoesNotQueueFirstAndRemovesPreparedDir() throws Exception {
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        ArchivePreview preview = archiveService.storeAndPreview(List.of(new MockMultipartFile(
                "files", "dash.zip", "application/zip", sampleZip()))).get(0);
        String uploadId = preview.uploadId();

        ImportQueueService queue = mock(ImportQueueService.class);
        CompareService compareService = mock(CompareService.class);
        when(compareService.resolveDatasetRemaps(anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Map.of());
        ProfileStore profileStore = mock(ProfileStore.class);
        ImporterController controller = new ImporterController(
                profileStore, queue, archiveService, compareService);

        ImportRequest req = new ImportRequest();
        req.baseUrl = "http://superset.local";
        req.username = "admin";
        req.password = "secret";

        ImportRequest.ArchiveSpec first = new ImportRequest.ArchiveSpec();
        first.uploadId = uploadId;
        first.endpoint = "assets";
        first.removeDb = true;
        first.selection.dashboards = List.of("dash-1");

        ImportRequest.ArchiveSpec second = new ImportRequest.ArchiveSpec();
        second.uploadId = UUID.randomUUID().toString(); // never uploaded
        second.endpoint = "assets";

        req.archives = List.of(first, second);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> controller.importJob(req));
        assertTrue(ex.getMessage().contains("upload not found"), ex.getMessage());

        verifyNoInteractions(queue);

        // Only the original preview upload remains; the prepared job dir was removed.
        try (var dirs = Files.list(tmp.resolve("uploads"))) {
            assertEquals(List.of(uploadId), dirs.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void submitFailureKeepsArchiveDirOfAlreadyQueuedJob() throws Exception {
        ArchiveService archiveService = new ArchiveService(
                tmp.resolve("uploads").toString(), 100, 1000, 500);
        ArchivePreview preview = archiveService.storeAndPreview(List.of(new MockMultipartFile(
                "files", "dash.zip", "application/zip", sampleZip()))).get(0);
        String uploadId = preview.uploadId();

        ImportQueueService queue = mock(ImportQueueService.class);
        List<Path> submittedDirs = new java.util.ArrayList<>();
        doAnswer(invocation -> {
            submittedDirs.add(Path.of((String) invocation.getArgument(1)));
            if (submittedDirs.size() == 2) {
                throw new RuntimeException("submit failed");
            }
            return invocation.getArgument(0);
        }).when(queue).submit(any(), any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), anyBoolean(), anyBoolean(), any(), any(), any());

        CompareService compareService = mock(CompareService.class);
        when(compareService.resolveDatasetRemaps(anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Map.of());
        ProfileStore profileStore = mock(ProfileStore.class);
        ImporterController controller = new ImporterController(
                profileStore, queue, archiveService, compareService);

        ImportRequest req = new ImportRequest();
        req.baseUrl = "http://superset.local";
        req.username = "admin";
        req.password = "secret";

        ImportRequest.ArchiveSpec first = new ImportRequest.ArchiveSpec();
        first.uploadId = uploadId;
        first.endpoint = "assets";
        first.removeDb = true;
        first.selection.dashboards = List.of("dash-1");

        ImportRequest.ArchiveSpec second = new ImportRequest.ArchiveSpec();
        second.uploadId = uploadId;
        second.endpoint = "assets";
        second.removeDb = true;
        second.selection.dashboards = List.of("dash-1");
        req.archives = List.of(first, second);

        RuntimeException ex = assertThrows(RuntimeException.class, () -> controller.importJob(req));
        assertTrue(ex.getMessage().contains("submit failed"), ex.getMessage());

        assertEquals(2, submittedDirs.size());
        assertTrue(Files.exists(submittedDirs.get(0).resolve("dash.zip")),
                "queued job archive must be kept");
        assertFalse(Files.exists(submittedDirs.get(1)),
                "unsubmitted prepared archive must be removed");
        try (var dirs = Files.list(tmp.resolve("uploads"))) {
            assertEquals(2, dirs.count(), "only original upload and queued job dir remain");
        }
    }

    @Test
    void profilePasswordIsRejectedForAnotherBaseUrlInCompare() {
        ImportQueueService queue = mock(ImportQueueService.class);
        CompareService compareService = mock(CompareService.class);
        ArchiveService archiveService = mock(ArchiveService.class);
        ProfileStore profileStore = mock(ProfileStore.class);
        when(profileStore.get("prod"))
                .thenReturn(new Profile("prod", "http://superset.local", "admin", "secret"));
        ImporterController controller = new ImporterController(
                profileStore, queue, archiveService, compareService);

        CompareRequest req = new CompareRequest();
        req.baseUrl = "http://evil.local";
        req.username = "admin";
        req.password = "";
        req.profile = "prod";
        req.archives = List.of(new ImportRequest.ArchiveSpec());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> controller.compare(req));
        assertTrue(ex.getMessage().contains("another base URL"), ex.getMessage());
        verifyNoInteractions(compareService);
    }

    @Test
    void profilePasswordIsRejectedForAnotherUsernameInImport() {
        ImportQueueService queue = mock(ImportQueueService.class);
        CompareService compareService = mock(CompareService.class);
        ArchiveService archiveService = mock(ArchiveService.class);
        ProfileStore profileStore = mock(ProfileStore.class);
        when(profileStore.get("prod"))
                .thenReturn(new Profile("prod", "http://superset.local", "admin", "secret"));
        ImporterController controller = new ImporterController(
                profileStore, queue, archiveService, compareService);

        ImportRequest req = new ImportRequest();
        req.baseUrl = "http://superset.local";
        req.username = "other";
        req.password = null;
        req.profile = "prod";
        req.archives = List.of(new ImportRequest.ArchiveSpec());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> controller.importJob(req));
        assertTrue(ex.getMessage().contains("another username"), ex.getMessage());
        verifyNoInteractions(compareService, queue);
    }

    @Test
    void compareRejectsUnknownEndpoint() {
        ImportQueueService queue = mock(ImportQueueService.class);
        CompareService compareService = mock(CompareService.class);
        ArchiveService archiveService = mock(ArchiveService.class);
        ProfileStore profileStore = mock(ProfileStore.class);
        ImporterController controller = new ImporterController(
                profileStore, queue, archiveService, compareService);

        CompareRequest req = new CompareRequest();
        req.baseUrl = "http://superset.local";
        req.username = "admin";
        req.password = "secret";
        ImportRequest.ArchiveSpec spec = new ImportRequest.ArchiveSpec();
        spec.uploadId = UUID.randomUUID().toString();
        spec.endpoint = "bogus";
        req.archives = List.of(spec);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> controller.compare(req));
        assertTrue(ex.getMessage().contains("unknown endpoint"), ex.getMessage());
        verifyNoInteractions(compareService);
    }

    @Test
    void parallelIdenticalCompareRequestsAreDeduplicated() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ImportQueueService queue = mock(ImportQueueService.class);
        CompareService compareService = mock(CompareService.class);
        ArchiveService archiveService = mock(ArchiveService.class);
        ProfileStore profileStore = mock(ProfileStore.class);
        when(compareService.compare(anyString(), anyString(), anyString(), anyList())).thenAnswer(inv -> {
            calls.incrementAndGet();
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return List.of(Map.of("status", "SAME"));
        });
        ImporterController controller = new ImporterController(
                profileStore, queue, archiveService, compareService);

        CompareRequest req = new CompareRequest();
        req.baseUrl = "http://superset.local";
        req.username = "admin";
        req.password = "secret";
        ImportRequest.ArchiveSpec spec = new ImportRequest.ArchiveSpec();
        spec.uploadId = UUID.randomUUID().toString();
        req.archives = List.of(spec);

        Thread first = new Thread(() -> controller.compare(req));
        first.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));

        AtomicReference<Map<String, Object>> secondResult = new AtomicReference<>();
        Thread second = new Thread(() -> secondResult.set(controller.compare(req)));
        second.start();
        long deadline = System.currentTimeMillis() + 2000;
        while (second.getState() != Thread.State.WAITING && calls.get() == 1
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        release.countDown();
        first.join(5000);
        second.join(5000);
        assertEquals(1, calls.get());
        assertTrue(secondResult.get().containsKey("results"));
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
