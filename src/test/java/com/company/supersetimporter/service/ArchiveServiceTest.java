package com.company.supersetimporter.service;

import com.company.supersetimporter.model.ArchivePreview;
import com.company.supersetimporter.model.ImportRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArchiveServiceTest {

    @TempDir
    Path tmp;

    private ArchiveService service() {
        return new ArchiveService(tmp.resolve("uploads").toString(), 100, 1000, 500);
    }

    static ByteArrayOutputStream sampleZip() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            put(z, "exp/metadata.yaml", "version: 1.0.0\ntype: Dashboard\ntimestamp: 'x'\n");
            put(z, "exp/databases/db.yaml", "database_name: mydb\nuuid: db-1\n");
            put(z, "exp/datasets/ds.yaml",
                    "table_name: t1\ncatalog: cat\nschema: null\nuuid: ds-1\ndatabase_uuid: db-1\n");
            put(z, "exp/charts/c1.yaml",
                    "slice_name: C1\nviz_type: table\nuuid: chart-1\ndataset_uuid: ds-1\n");
            put(z, "exp/charts/c2.yaml",
                    "slice_name: C2\nviz_type: table\nuuid: chart-2\ndataset_uuid: ds-1\n");
            put(z, "exp/dashboards/d.yaml",
                    "dashboard_title: My dash\nslug: my-dash\nuuid: dash-1\nposition:\n"
                            + "  CHART-1:\n    type: CHART\n    meta:\n      uuid: chart-1\n"
                            + "  ROOT_ID:\n    type: ROOT\n");
        }
        return bos;
    }

    private static void put(ZipOutputStream z, String name, String content) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(content.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }

    private static List<String> entries(byte[] zip) throws Exception {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                names.add(e.getName());
            }
        }
        return names;
    }

    private static String entryContent(byte[] zip, String suffix) throws Exception {
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.getName().endsWith(suffix)) {
                    return new String(zin.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        return null;
    }

    @Test
    void previewParsesArchive() throws Exception {
        byte[] zip = sampleZip().toByteArray();
        MockMultipartFile file = new MockMultipartFile("files", "dash.zip", "application/zip", zip);
        List<ArchivePreview> previews = service().storeAndPreview(List.of(file));
        assertEquals(1, previews.size());
        ArchivePreview p = previews.get(0);
        assertEquals("dash.zip", p.fileName());
        assertEquals("Dashboard", p.metadataType());
        assertEquals(1, p.dashboards().size());
        assertEquals("My dash", p.dashboards().get(0).title());
        assertEquals(List.of("chart-1"), p.dashboards().get(0).chartUuids());
        assertEquals(2, p.charts().size());
        assertEquals(1, p.datasets().size());
        assertEquals(1, p.databases().size());
        assertNotNull(p.uploadId());
    }

    @Test
    void parseRejectsUnsafeEntryPathsEvenWithoutPreflightValidation() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            put(z, "exp/metadata.yaml", "version: 1.0.0\ntype: Dashboard\n");
            put(z, "../escape.yaml", "x: 1\n");
        }
        ArchiveService svc = service();
        assertThrows(IllegalArgumentException.class, () -> svc.analyzeBytes(bos.toByteArray()));
        assertThrows(IllegalArgumentException.class, () -> svc.storeExported(bos.toByteArray(), "bad.zip"));
    }

    @Test
    void storeExportedArchiveIsPreviewedAndStoredLikeUpload() throws Exception {
        ArchiveService svc = service();
        ArchivePreview p = svc.storeExported(sampleZip().toByteArray(), "dashboard_export_7.zip");
        assertEquals("dashboard_export_7.zip", p.fileName());
        assertEquals(1, p.dashboards().size());
        assertNotNull(svc.uploadZipPath(p.uploadId()));
        assertThrows(IllegalArgumentException.class,
                () -> svc.storeExported(new byte[] {1, 2, 3}, "bad.zip"));
    }

    @Test
    void assetsEndpointSetsTypeAndDropsDatabases() throws Exception {
        ArchiveService svc = service();
        ArchivePreview p = svc.storeAndPreview(List.of(new MockMultipartFile(
                "files", "dash.zip", "application/zip", sampleZip().toByteArray()))).get(0);
        ImportRequest.Selection sel = new ImportRequest.Selection();
        sel.dashboards = List.of("dash-1");
        sel.charts = List.of("chart-1", "chart-2");
        sel.datasets = List.of("ds-1");

        byte[] out = svc.buildFiltered(sampleZip().toByteArray(), "assets", true, false, false, sel);
        String meta = entryContent(out, "metadata.yaml");
        assertTrue(meta.contains("type: assets"));
        List<String> names = entries(out);
        assertFalse(names.stream().anyMatch(n -> n.contains("databases/")));
        assertTrue(names.stream().anyMatch(n -> n.contains("dashboards/d.yaml")));
        assertTrue(names.stream().anyMatch(n -> n.contains("charts/c1.yaml")));
        assertTrue(names.stream().anyMatch(n -> n.contains("charts/c2.yaml")));
        assertNotNull(p);
    }

    @Test
    void dashboardEndpointKeepsOnlyNeededChartsAndRemovesType() throws Exception {
        ArchiveService svc = service();
        ImportRequest.Selection sel = new ImportRequest.Selection();
        sel.dashboards = List.of("dash-1");

        byte[] out = svc.buildFiltered(sampleZip().toByteArray(), "dashboard", false, false, false, sel);
        String meta = entryContent(out, "metadata.yaml");
        assertFalse(meta.contains("type:"));
        List<String> names = entries(out);
        assertTrue(names.stream().anyMatch(n -> n.contains("charts/c1.yaml")));
        assertFalse(names.stream().anyMatch(n -> n.contains("charts/c2.yaml")));
        assertTrue(names.stream().anyMatch(n -> n.contains("datasets/ds.yaml")));
        assertTrue(names.stream().anyMatch(n -> n.contains("databases/db.yaml")));
    }

    @Test
    void dashboardOnlyEndpointSendsOnlyDashboardWithAssetsType() throws Exception {
        ArchiveService svc = service();
        ImportRequest.Selection sel = new ImportRequest.Selection();
        sel.dashboards = List.of("dash-1");

        byte[] out = svc.buildFiltered(sampleZip().toByteArray(), "dashboard_only", false, false, false, sel);
        String meta = entryContent(out, "metadata.yaml");
        assertTrue(meta.contains("type: assets"));
        List<String> names = entries(out);
        assertTrue(names.stream().anyMatch(n -> n.contains("dashboards/d.yaml")));
        assertFalse(names.stream().anyMatch(n -> n.contains("charts/")));
        assertFalse(names.stream().anyMatch(n -> n.contains("datasets/")));
        assertFalse(names.stream().anyMatch(n -> n.contains("databases/")));
    }

    @Test
    void databaseEndpointKeepsOnlyDatabases() throws Exception {
        ArchiveService svc = service();
        ImportRequest.Selection sel = new ImportRequest.Selection();
        sel.databases = List.of("db-1");

        byte[] out = svc.buildFiltered(sampleZip().toByteArray(), "database", false, false, false, sel);
        List<String> names = entries(out);
        assertTrue(names.stream().anyMatch(n -> n.contains("databases/db.yaml")));
        assertFalse(names.stream().anyMatch(n -> n.contains("dashboards/")));
        assertFalse(names.stream().anyMatch(n -> n.contains("charts/")));
        assertFalse(names.stream().anyMatch(n -> n.contains("datasets/")));
    }

    @Test
    void remapDatasetToTargetDatabaseDropsArchiveDatabase() throws Exception {
        ArchiveService svc = service();
        ImportRequest.Selection sel = new ImportRequest.Selection();
        sel.dashboards = List.of("dash-1");
        sel.charts = List.of("chart-1");
        sel.datasets = List.of("ds-1");
        sel.databases = List.of("db-1");

        Map<String, ArchiveService.DatasetTarget> targets = Map.of(
                "ds-1", new ArchiveService.DatasetTarget("db-target", "target_cat", "public"));

        byte[] out = svc.buildFiltered(sampleZip().toByteArray(), "assets", false,
                false, false, sel, targets);
        String ds = entryContent(out, "datasets/ds.yaml");
        assertNotNull(ds);
        assertTrue(ds.contains("database_uuid: db-target"), ds);
        assertTrue(ds.contains("catalog: target_cat"), ds);
        assertTrue(ds.contains("schema: public"), ds);
        assertTrue(ds.contains("table_name: t1"), ds);
        List<String> names = entries(out);
        assertTrue(names.stream().noneMatch(n -> n.contains("databases/")), names.toString());
        assertTrue(names.stream().anyMatch(n -> n.contains("charts/c1.yaml")));
        String meta = entryContent(out, "metadata.yaml");
        assertTrue(meta.contains("type: assets"));
    }

    @Test
    void remapKeepsArchiveDatabaseStillUsedByNonRemappedDataset() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            put(z, "exp/metadata.yaml", "version: 1.0.0\ntype: Dashboard\ntimestamp: 'x'\n");
            put(z, "exp/databases/db.yaml", "database_name: mydb\nuuid: db-1\n");
            put(z, "exp/datasets/ds1.yaml",
                    "table_name: t1\ncatalog: cat\nschema: null\nuuid: ds-1\ndatabase_uuid: db-1\n");
            put(z, "exp/datasets/ds2.yaml",
                    "table_name: t2\ncatalog: cat\nschema: null\nuuid: ds-2\ndatabase_uuid: db-1\n");
        }
        ArchiveService svc = service();
        ImportRequest.Selection sel = new ImportRequest.Selection();
        sel.datasets = List.of("ds-1", "ds-2");
        sel.databases = List.of("db-1");
        Map<String, ArchiveService.DatasetTarget> targets = Map.of(
                "ds-1", new ArchiveService.DatasetTarget("db-target", "target_cat", "public"));

        byte[] out = svc.buildFiltered(bos.toByteArray(), "assets", false,
                false, false, sel, targets);
        List<String> names = entries(out);
        assertTrue(names.stream().anyMatch(n -> n.contains("databases/db.yaml")), names.toString());
        assertTrue(entryContent(out, "datasets/ds1.yaml").contains("database_uuid: db-target"));
        assertTrue(entryContent(out, "datasets/ds2.yaml").contains("database_uuid: db-1"));
    }

    @Test
    void targetNameReturnsDashboardTitle() throws Exception {
        ArchiveService svc = service();
        assertEquals("My dash", svc.targetName(sampleZip().toByteArray()));
    }

    @Test
    void rejectsEmptySelection() throws Exception {
        ArchiveService svc = service();
        ImportRequest.Selection sel = new ImportRequest.Selection();
        assertThrows(IllegalArgumentException.class, () ->
                svc.buildFiltered(sampleZip().toByteArray(), "assets", true, false, false, sel));
    }

    @Test
    void restoreUploadCreatesIndependentPreviewOfSavedOriginal() throws Exception {
        ArchiveService svc = service();
        ArchivePreview original = svc.storeAndPreview(List.of(
                new MockMultipartFile("files", "dash.zip", "application/zip",
                        sampleZip().toByteArray()))).get(0);
        Path source = svc.uploadZipPath(original.uploadId());

        ArchivePreview restored = svc.restoreUpload(source);

        assertNotEquals(original.uploadId(), restored.uploadId());
        assertEquals("dash.zip", restored.fileName());
        assertEquals(original.dashboards(), restored.dashboards());
        Path restoredPath = svc.uploadZipPath(restored.uploadId());
        assertTrue(Files.exists(restoredPath));
        assertArrayEquals(Files.readAllBytes(source), Files.readAllBytes(restoredPath));
    }
}
