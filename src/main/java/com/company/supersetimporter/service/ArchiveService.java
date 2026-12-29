package com.company.supersetimporter.service;

import com.company.supersetimporter.model.ArchivePreview;
import com.company.supersetimporter.model.ImportRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.yaml.snakeyaml.Yaml;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Parses uploaded Superset dashboard-export archives (preview) and builds
 * filtered archives for a selected endpoint / subset of entities.
 */
@Service
public class ArchiveService {

    private static final Pattern TYPE_LINE = Pattern.compile("(?m)^type:.*$");

    private final Path uploadsDir;
    private final int maxFiles;
    private final int maxEntries;
    private final long maxUncompressedBytes;

    public ArchiveService(
            @Value("${importer.uploads-dir:./data/uploads}") String uploads,
            @Value("${importer.max-files:100}") int maxFiles,
            @Value("${importer.max-zip-entries:1000}") int maxEntries,
            @Value("${importer.max-uncompressed-mb:500}") int maxUncompressedMb) {
        this.uploadsDir = Path.of(uploads).toAbsolutePath().normalize();
        this.maxFiles = maxFiles;
        this.maxEntries = maxEntries;
        this.maxUncompressedBytes = maxUncompressedMb * 1024L * 1024L;
        try {
            Files.createDirectories(uploadsDir);
        } catch (IOException e) {
            throw new RuntimeException("cannot create uploads dir: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------------
    // Upload + preview
    // ---------------------------------------------------------------------

    public List<ArchivePreview> storeAndPreview(List<MultipartFile> files) {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("no files uploaded");
        }
        if (files.size() > maxFiles) {
            throw new IllegalArgumentException("too many files (limit " + maxFiles + ")");
        }
        List<ArchivePreview> result = new ArrayList<>();
        for (MultipartFile f : files) {
            result.add(storeOne(f));
        }
        return result;
    }

    private ArchivePreview storeOne(MultipartFile f) {
        String name = f.getOriginalFilename();
        if (name == null || !name.toLowerCase().endsWith(".zip")) {
            throw new IllegalArgumentException("not a .zip file: " + name);
        }
        if (f.isEmpty()) {
            throw new IllegalArgumentException("empty file: " + name);
        }
        byte[] bytes;
        try {
            bytes = f.getBytes();
            ZipProcessor.validate(bytes, maxEntries, maxUncompressedBytes);
        } catch (IOException e) {
            throw new IllegalArgumentException(name + ": " + e.getMessage());
        }

        Parsed parsed;
        try {
            parsed = parse(bytes);
        } catch (Exception e) {
            throw new IllegalArgumentException(name + ": cannot read archive: " + e.getMessage());
        }

        String uploadId = UUID.randomUUID().toString();
        String safeName = sanitize(name);
        Path dir = uploadsDir.resolve(uploadId);
        try {
            Files.createDirectories(dir);
            Files.write(dir.resolve(safeName), bytes);
        } catch (IOException e) {
            throw new RuntimeException("cannot store upload: " + e.getMessage(), e);
        }

        return toPreview(uploadId, name, bytes.length, parsed);
    }

    private ArchivePreview toPreview(String uploadId, String fileName, long size, Parsed parsed) {
        return new ArchivePreview(
                uploadId, fileName, size,
                parsed.metadataVersion, parsed.metadataType,
                parsed.dashboards.stream().map(d -> new ArchivePreview.DashboardInfo(
                        d.uuid, d.title, d.slug, d.chartUuids.size(), d.chartUuids)).toList(),
                parsed.charts.values().stream().map(c -> new ArchivePreview.ChartInfo(
                        c.uuid, c.name, c.vizType, c.datasetUuid)).toList(),
                parsed.datasets.values().stream().map(d -> new ArchivePreview.DatasetInfo(
                        d.uuid, d.tableName, d.schema, d.catalog, d.databaseUuid)).toList(),
                parsed.databases.values().stream().map(d -> new ArchivePreview.DatabaseInfo(
                        d.uuid, d.name)).toList());
    }

    /** Parsed archive: preview plus raw YAML maps keyed by uuid (for comparison with the server). */
    public record ArchiveData(
            ArchivePreview preview,
            Map<String, Map<String, Object>> dashboards,
            Map<String, Map<String, Object>> charts,
            Map<String, Map<String, Object>> datasets,
            Map<String, Map<String, Object>> databases) {
    }

    public ArchiveData analyze(String uploadId) {
        Uploaded up = loadUpload(uploadId);
        byte[] bytes = up.bytes();
        Parsed parsed;
        try {
            parsed = parse(bytes);
        } catch (Exception e) {
            throw new IllegalArgumentException("cannot parse archive: " + e.getMessage());
        }
        ArchivePreview preview = toPreview(uploadId, up.fileName(), bytes.length, parsed);
        return new ArchiveData(preview, parsed.rawDashboards, parsed.rawCharts,
                parsed.rawDatasets, parsed.rawDatabases);
    }

    public ArchiveData analyzeBytes(byte[] zip) {
        try {
            Parsed parsed = parse(zip);
            ArchivePreview preview = toPreview("", "archive.zip", zip.length, parsed);
            return new ArchiveData(preview, parsed.rawDashboards, parsed.rawCharts,
                    parsed.rawDatasets, parsed.rawDatabases);
        } catch (Exception e) {
            throw new IllegalArgumentException("cannot parse archive: " + e.getMessage());
        }
    }

    /** Human-readable title of the main objects in a filtered archive (for history/log). */
    public String targetName(byte[] zip) {
        try {
            Parsed p = parse(zip);
            java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
            for (DashboardRaw d : p.dashboards) {
                if (d.title() != null && !d.title().isBlank()) {
                    names.add(d.title());
                }
            }
            if (names.isEmpty()) {
                for (ChartRaw c : p.charts.values()) {
                    if (c.name() != null && !c.name().isBlank()) {
                        names.add(c.name());
                    }
                }
            }
            if (names.isEmpty()) {
                for (DatasetRaw d : p.datasets.values()) {
                    if (d.tableName() != null && !d.tableName().isBlank()) {
                        names.add(d.tableName());
                    }
                }
            }
            if (names.isEmpty()) {
                for (DatabaseRaw d : p.databases.values()) {
                    if (d.name() != null && !d.name().isBlank()) {
                        names.add(d.name());
                    }
                }
            }
            String joined = String.join(", ", names);
            return joined.length() > 990 ? joined.substring(0, 987) + "..." : joined;
        } catch (Exception e) {
            return null;
        }
    }

    public record Uploaded(String uploadId, String fileName, byte[] bytes) {
    }

    /** Load a previously uploaded archive by uploadId. */
    public Uploaded loadUpload(String uploadId) {
        if (uploadId == null || !uploadId.matches("[0-9a-fA-F-]{36}")) {
            throw new IllegalArgumentException("invalid uploadId");
        }
        Path dir = uploadsDir.resolve(uploadId).normalize();
        if (!dir.startsWith(uploadsDir) || !Files.isDirectory(dir)) {
            throw new IllegalArgumentException("upload not found: " + uploadId);
        }
        try (Stream<Path> s = Files.list(dir)) {
            Path file = s.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".zip"))
                    .findFirst().orElse(null);
            if (file == null) {
                throw new IllegalArgumentException("upload not found: " + uploadId);
            }
            return new Uploaded(uploadId, file.getFileName().toString(), Files.readAllBytes(file));
        } catch (IOException e) {
            throw new RuntimeException("cannot read upload: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------------
    // Filtering
    // ---------------------------------------------------------------------

    /**
     * Build a filtered ZIP containing only the entities selected for the given
     * endpoint (plus their dependencies). For {@code assets} metadata type is set
     * to {@code assets}; for other endpoints the {@code type} line is removed so
     * any importer accepts the file.
     */
    /**
     * Target metadata used to re-attach an existing dataset (matched by UUID on the
     * target server) to the database it already uses there. Superset refuses to
     * move an existing dataset to another database during import (same-UUID insert
     * conflicts), so the bundle has to reference the target's database/catalog/schema.
     */
    public record DatasetTarget(String databaseUuid, String catalog, String schema) {
    }

    public byte[] buildFiltered(byte[] zip, String endpoint, boolean removeDb,
                                boolean syncColumns, boolean syncMetrics,
                                ImportRequest.Selection selection) throws IOException {
        return buildFiltered(zip, endpoint, removeDb, syncColumns, syncMetrics, selection, Map.of());
    }

    public byte[] buildFiltered(byte[] zip, String endpoint, boolean removeDb,
                                boolean syncColumns, boolean syncMetrics,
                                ImportRequest.Selection selection,
                                Map<String, DatasetTarget> datasetTargets) throws IOException {
        Parsed p = parse(zip);
        String ep = endpoint == null ? "assets" : endpoint;

        Set<String> selDash = new HashSet<>();
        Set<String> selChart = new HashSet<>();
        Set<String> selDataset = new HashSet<>();
        Set<String> selDb = new HashSet<>();
        if (selection != null) {
            if (selection.dashboards != null) selDash.addAll(selection.dashboards);
            if (selection.charts != null) selChart.addAll(selection.charts);
            if (selection.datasets != null) selDataset.addAll(selection.datasets);
            if (selection.databases != null) selDb.addAll(selection.databases);
        }

        boolean skipDb = "assets".equals(ep) && removeDb;
        if (skipDb) {
            selDb.clear();
        }
        boolean dashboardOnly = "dashboard_only".equals(ep);

        switch (ep) {
            case "dashboard", "dashboard_only" -> {
                selChart.clear();
                selDataset.clear();
                selDb.clear();
            }
            case "chart" -> {
                selDash.clear();
                selDataset.clear();
                selDb.clear();
            }
            case "dataset" -> {
                selDash.clear();
                selChart.clear();
                selDb.clear();
            }
            case "database" -> {
                selDash.clear();
                selChart.clear();
                selDataset.clear();
            }
            default -> {
                // assets: all categories selectable
            }
        }

        // Dependency closure: dashboard -> charts -> datasets -> databases.
        // For dashboard_only the dashboard is sent alone (assets+sparse reuses
        // existing charts/datasets on the server).
        boolean changed = !dashboardOnly;
        if (dashboardOnly) {
            selChart.clear();
            selDataset.clear();
            selDb.clear();
        }
        while (changed) {
            changed = false;
            for (DashboardRaw d : p.dashboards) {
                if (d.uuid != null && selDash.contains(d.uuid)) {
                    for (String cu : d.chartUuids) {
                        if (p.charts.containsKey(cu) && selChart.add(cu)) {
                            changed = true;
                        }
                    }
                }
            }
            for (ChartRaw c : p.charts.values()) {
                if (c.uuid != null && selChart.contains(c.uuid)
                        && c.datasetUuid != null && p.datasets.containsKey(c.datasetUuid)
                        && selDataset.add(c.datasetUuid)) {
                    changed = true;
                }
            }
            if (!skipDb) {
                for (DatasetRaw ds : p.datasets.values()) {
                    if (ds.uuid != null && selDataset.contains(ds.uuid)
                            && ds.databaseUuid != null && p.databases.containsKey(ds.databaseUuid)
                            && selDb.add(ds.databaseUuid)) {
                        changed = true;
                    }
                }
            }
        }

        if (selDash.isEmpty() && selChart.isEmpty() && selDataset.isEmpty() && selDb.isEmpty()) {
            throw new IllegalArgumentException("nothing selected for archive");
        }

        Map<String, DatasetTarget> remaps = datasetTargets == null ? Map.of() : datasetTargets;
        // Original archive database files that only served datasets re-attached to
        // another (already existing on the target) database must not be imported.
        Set<String> movedFromDb = new HashSet<>();
        Set<String> stillUsedArchiveDb = new HashSet<>();
        for (DatasetRaw ds : p.datasets.values()) {
            if (ds.uuid == null || !selDataset.contains(ds.uuid) || ds.databaseUuid == null) {
                continue;
            }
            DatasetTarget t = remaps.get(ds.uuid);
            if (t != null && t.databaseUuid() != null
                    && !t.databaseUuid().equals(ds.databaseUuid)) {
                movedFromDb.add(ds.databaseUuid);
            } else {
                stillUsedArchiveDb.add(ds.databaseUuid);
            }
        }
        Set<String> dropArchiveDb = new HashSet<>(movedFromDb);
        dropArchiveDb.removeAll(stillUsedArchiveDb);

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zout = new ZipOutputStream(bos)) {
            String root = p.rootName;
            for (Map.Entry<String, byte[]> e : p.files.entrySet()) {
                String rel = e.getKey();
                boolean include;
                if (rel.equals("metadata.yaml")) {
                    include = true;
                } else if (rel.startsWith("dashboards/")) {
                    RawUuid raw = p.rawByFile.get(rel);
                    include = raw != null && raw.uuid != null && selDash.contains(raw.uuid);
                } else if (rel.startsWith("charts/")) {
                    RawUuid raw = p.rawByFile.get(rel);
                    include = raw != null && raw.uuid != null && selChart.contains(raw.uuid);
                } else if (rel.startsWith("datasets/")) {
                    RawUuid raw = p.rawByFile.get(rel);
                    include = raw != null && raw.uuid != null && selDataset.contains(raw.uuid);
                } else if (rel.startsWith("databases/")) {
                    RawUuid raw = p.rawByFile.get(rel);
                    include = raw != null && raw.uuid != null && selDb.contains(raw.uuid)
                            && !dropArchiveDb.contains(raw.uuid);
                } else if (rel.startsWith("themes/")) {
                    include = "assets".equals(ep);
                } else {
                    include = false;
                }
                if (!include) {
                    continue;
                }
                byte[] content = e.getValue();
                if (rel.equals("metadata.yaml")) {
                    content = transformMetadata(new String(content, StandardCharsets.UTF_8), ep)
                            .getBytes(StandardCharsets.UTF_8);
                } else if (rel.startsWith("datasets/")) {
                    RawUuid raw = p.rawByFile.get(rel);
                    DatasetTarget target = raw != null && raw.uuid != null ? remaps.get(raw.uuid) : null;
                    if (target != null) {
                        content = rewriteDatasetTarget(content, target);
                    }
                }
                zout.putNextEntry(new ZipEntry(root + "/" + rel));
                zout.write(content);
                zout.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private static String transformMetadata(String content, String endpoint) {
        if ("assets".equals(endpoint) || "dashboard_only".equals(endpoint)) {
            if (TYPE_LINE.matcher(content).find()) {
                return TYPE_LINE.matcher(content).replaceAll("type: assets");
            }
            return content + (content.endsWith("\n") || content.isEmpty() ? "" : "\n") + "type: assets\n";
        }
        // Other importers accept metadata without a `type` line.
        return TYPE_LINE.matcher(content).replaceAll("");
    }

    @SuppressWarnings("unchecked")
    private static byte[] rewriteDatasetTarget(byte[] content, DatasetTarget target) throws IOException {
        try {
            Yaml yaml = new Yaml();
            Object loaded = yaml.load(new String(content, StandardCharsets.UTF_8));
            if (!(loaded instanceof Map<?, ?> raw)) {
                return content;
            }
            Map<Object, Object> map = new LinkedHashMap<>((Map<Object, Object>) raw);
            map.put("database_uuid", target.databaseUuid());
            map.put("catalog", target.catalog());
            map.put("schema", target.schema());
            return yaml.dump(map).getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IOException("cannot rewrite dataset YAML: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------------
    // Parsing helpers
    // ---------------------------------------------------------------------

    private record RawUuid(String uuid) {
    }

    private static class Parsed {
        String rootName = "export";
        String metadataVersion;
        String metadataType;
        final Map<String, byte[]> files = new LinkedHashMap<>();
        final Map<String, RawUuid> rawByFile = new LinkedHashMap<>();
        final List<DashboardRaw> dashboards = new ArrayList<>();
        final Map<String, ChartRaw> charts = new LinkedHashMap<>();
        final Map<String, DatasetRaw> datasets = new LinkedHashMap<>();
        final Map<String, DatabaseRaw> databases = new LinkedHashMap<>();
        final Map<String, Map<String, Object>> rawDashboards = new LinkedHashMap<>();
        final Map<String, Map<String, Object>> rawCharts = new LinkedHashMap<>();
        final Map<String, Map<String, Object>> rawDatasets = new LinkedHashMap<>();
        final Map<String, Map<String, Object>> rawDatabases = new LinkedHashMap<>();
    }

    private record DashboardRaw(String uuid, String title, String slug, List<String> chartUuids) {
    }

    private record ChartRaw(String uuid, String name, String vizType, String datasetUuid) {
    }

    private record DatasetRaw(String uuid, String tableName, String schema, String catalog, String databaseUuid) {
    }

    private record DatabaseRaw(String uuid, String name) {
    }

    private Parsed parse(byte[] zip) throws IOException {
        Parsed p = new Parsed();
        boolean rootSet = false;
        byte[] buf = new byte[8192];
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName();
                if (!rootSet && name.contains("/")) {
                    p.rootName = name.substring(0, name.indexOf('/'));
                    rootSet = true;
                }
                if (!entry.isDirectory()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    int r;
                    while ((r = zin.read(buf)) > 0) {
                        out.write(buf, 0, r);
                    }
                    String rel = stripFirst(name);
                    byte[] content = out.toByteArray();
                    p.files.put(rel, content);
                    if (rel.endsWith(".yaml") || rel.endsWith(".yml")) {
                        try {
                            Object loaded = new Yaml().load(new String(content, StandardCharsets.UTF_8));
                            if (loaded instanceof Map<?, ?> m) {
                                registerYaml(p, rel, m);
                            }
                        } catch (Exception ignored) {
                            // non-fatal: unknown YAML shape
                        }
                    }
                }
                zin.closeEntry();
            }
        }
        return p;
    }

    @SuppressWarnings("unchecked")
    private void registerYaml(Parsed p, String rel, Map<?, ?> rawMap) {
        Map<String, Object> m = (Map<String, Object>) rawMap;
        if (rel.equals("metadata.yaml")) {
            p.metadataVersion = str(m.get("version"));
            p.metadataType = str(m.get("type"));
        } else if (rel.startsWith("dashboards/")) {
            String uuid = str(m.get("uuid"));
            List<String> chartUuids = new ArrayList<>();
            Object pos = m.get("position");
            if (pos instanceof Map<?, ?> pm) {
                for (Object v : pm.values()) {
                    if (v instanceof Map<?, ?> child
                            && "CHART".equals(child.get("type"))
                            && child.get("meta") instanceof Map<?, ?> meta) {
                        String cu = str(meta.get("uuid"));
                        if (cu != null && !chartUuids.contains(cu)) {
                            chartUuids.add(cu);
                        }
                    }
                }
            }
            p.dashboards.add(new DashboardRaw(uuid, str(m.get("dashboard_title")),
                    str(m.get("slug")), chartUuids));
            p.rawByFile.put(rel, new RawUuid(uuid));
            if (uuid != null) {
                p.rawDashboards.put(uuid, m);
            }
        } else if (rel.startsWith("charts/")) {
            String uuid = str(m.get("uuid"));
            p.charts.put(uuid, new ChartRaw(uuid, str(m.get("slice_name")),
                    str(m.get("viz_type")), str(m.get("dataset_uuid"))));
            p.rawByFile.put(rel, new RawUuid(uuid));
            if (uuid != null) {
                p.rawCharts.put(uuid, m);
            }
        } else if (rel.startsWith("datasets/")) {
            String uuid = str(m.get("uuid"));
            p.datasets.put(uuid, new DatasetRaw(uuid, str(m.get("table_name")),
                    str(m.get("schema")), str(m.get("catalog")), str(m.get("database_uuid"))));
            p.rawByFile.put(rel, new RawUuid(uuid));
            if (uuid != null) {
                p.rawDatasets.put(uuid, m);
            }
        } else if (rel.startsWith("databases/")) {
            String uuid = str(m.get("uuid"));
            p.databases.put(uuid, new DatabaseRaw(uuid, str(m.get("database_name"))));
            p.rawByFile.put(rel, new RawUuid(uuid));
            if (uuid != null) {
                p.rawDatabases.put(uuid, m);
            }
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String stripFirst(String name) {
        int i = name.indexOf('/');
        return i < 0 ? name : name.substring(i + 1);
    }

    private static String sanitize(String name) {
        String base = name.replaceAll("[^a-zA-Z0-9._-]", "_");
        return base.isBlank() ? "upload.zip" : base;
    }

    /**
     * Save the filtered archive for a new job under {@code uploads/{jobId}/}
     * and return that directory.
     */
    public Path createJobArchive(String jobId, String fileName, byte[] zip) throws IOException {
        Path dir = uploadsDir.resolve(jobId);
        Files.createDirectories(dir);
        Files.write(dir.resolve(sanitize(fileName)), zip);
        return dir;
    }

    public Path getUploadsDir() {
        return uploadsDir;
    }
}
