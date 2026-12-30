package com.company.supersetimporter.service;

import com.company.supersetimporter.model.ArchivePreview;
import com.company.supersetimporter.model.Job;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortableArchivePathsTest {

    @TempDir
    Path tmp;

    @Test
    void movedUploadsResolveArchiveSourceReuseAndRetry() throws Exception {
        Path oldUploads = tmp.resolve("old-data/uploads");
        Path newUploads = tmp.resolve("new-data/uploads");
        Files.createDirectories(tmp.resolve("new-data"));

        String id = UUID.randomUUID().toString();
        Path oldJobDir = oldUploads.resolve(id);
        Files.createDirectories(oldJobDir.resolve("source"));
        byte[] zip = sampleZip();
        Files.write(oldJobDir.resolve("filtered.zip"), zip);
        Files.write(oldJobDir.resolve("source/original.zip"), zip);

        // Simulate moving the whole data folder to another path/computer.
        Files.move(oldUploads, newUploads);
        // Make the moved folder look old for the orphan-cleanup age check; it must
        // still be protected because the job history references it.
        long oldTime = System.currentTimeMillis() - 60L * 24 * 3600 * 1000;
        Files.setLastModifiedTime(newUploads.resolve(id), FileTime.fromMillis(oldTime));

        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("new-data/importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                newUploads.toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = null;
        try {
            Job old = new Job();
            old.setId(id);
            old.setStatus("DONE");
            old.setEndpoint("assets");
            old.setArchiveDir(oldJobDir.toString()); // stale absolute path from the old location
            old.setFileName("filtered.zip");
            old.setBaseUrl("http://127.0.0.1:1");
            old.setUsername("user");
            old.setPassword("pass");
            old.setCreatedAt(JobStore.now());
            store.insert(old);

            queue = new ImportQueueService(
                    store, compareService,
                    newUploads.toString(), tmp.resolve("new-data/logs").toString(),
                    50, 30, 2, 2);

            Path archive = queue.jobArchive(id);
            assertEquals(newUploads.resolve(id).resolve("filtered.zip").toAbsolutePath().normalize(),
                    archive.toAbsolutePath().normalize());
            Path source = queue.jobSource(id);
            assertEquals(newUploads.resolve(id).resolve("source/original.zip").toAbsolutePath().normalize(),
                    source.toAbsolutePath().normalize());

            ArchivePreview preview = archiveService.restoreUpload(source);
            assertFalse(preview.dashboards().isEmpty());
            assertEquals("dash-1", preview.dashboards().get(0).uuid());

            String newId = queue.retry(id);
            Job retried = store.get(newId);
            Path newDir = Path.of(retried.getArchiveDir());
            assertTrue(newDir.toAbsolutePath().normalize().startsWith(newUploads.toAbsolutePath().normalize()));
            assertTrue(Files.exists(newDir.resolve("filtered.zip")));
            assertTrue(Files.exists(newUploads.resolve(id).resolve("source/original.zip")));
        } finally {
            if (queue != null) {
                queue.shutdown();
            }
            store.close();
        }
    }

    @Test
    void cleanupDeletesExpiredMovedJobFolderInsideCurrentUploads() throws Exception {
        Path oldUploads = tmp.resolve("old-data/uploads");
        Path newUploads = tmp.resolve("new-data/uploads");
        Files.createDirectories(tmp.resolve("new-data"));

        String id = UUID.randomUUID().toString();
        Path oldJobDir = oldUploads.resolve(id);
        Files.createDirectories(oldJobDir.resolve("source"));
        Files.writeString(oldJobDir.resolve("filtered.zip"), "old");
        Files.writeString(oldJobDir.resolve("source/original.zip"), "original");

        Files.move(oldUploads, newUploads);
        Path keepDir = newUploads.resolve("recent-unrelated");
        Files.createDirectories(keepDir);
        Files.writeString(keepDir.resolve("marker.txt"), "keep");

        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("new-data/importer").toString(), crypto);
        ArchiveService archiveService = new ArchiveService(
                newUploads.toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = null;
        try {
            Job old = new Job();
            old.setId(id);
            old.setStatus("DONE");
            old.setEndpoint("assets");
            old.setArchiveDir(oldJobDir.toString());
            old.setFileName("filtered.zip");
            old.setCreatedAt("2000-01-01 00:00:00");
            store.insert(old);

            queue = new ImportQueueService(
                    store, compareService,
                    newUploads.toString(), tmp.resolve("new-data/logs").toString(),
                    50, 30, 2, 2);

            assertFalse(Files.exists(newUploads.resolve(id)),
                    "expired moved job folder must be removed from current uploads");
            assertTrue(Files.exists(keepDir.resolve("marker.txt")),
                    "recent unrelated folder must be kept");
        } finally {
            if (queue != null) {
                queue.shutdown();
            }
            store.close();
        }
    }

    @Test
    void cleanupIgnoresStoredPathOutsideCurrentUploads() throws Exception {
        Path foreign = tmp.resolve("foreign-dir");
        Files.createDirectories(foreign);
        Path keep = foreign.resolve("keep.txt");
        Files.writeString(keep, "do not delete");

        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        Path uploads = tmp.resolve("uploads");
        ArchiveService archiveService = new ArchiveService(
                uploads.toString(), 100, 1000, 500);
        CompareService compareService = new CompareService(archiveService, 2, 2, 4);
        ImportQueueService queue = null;
        try {
            Job old = new Job();
            old.setId(UUID.randomUUID().toString());
            old.setStatus("DONE");
            old.setEndpoint("assets");
            old.setArchiveDir(foreign.toString());
            old.setFileName("filtered.zip");
            old.setCreatedAt("2000-01-01 00:00:00");
            store.insert(old);

            queue = new ImportQueueService(
                    store, compareService,
                    uploads.toString(), tmp.resolve("logs").toString(),
                    50, 30, 2, 2);

            assertTrue(Files.exists(keep), "paths outside current uploads must never be deleted");
            assertTrue(Files.isDirectory(foreign));
        } finally {
            if (queue != null) {
                queue.shutdown();
            }
            store.close();
        }
    }

    private static byte[] sampleZip() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            put(z, "exp/metadata.yaml", "version: 1.0.0\ntype: Dashboard\ntimestamp: 'x'\n");
            put(z, "exp/dashboards/d.yaml",
                    "dashboard_title: My dash\nslug: my-dash\nuuid: dash-1\nposition:\n"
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
