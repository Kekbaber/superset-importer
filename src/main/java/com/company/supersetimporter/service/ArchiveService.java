package com.company.supersetimporter.service;

import com.company.supersetimporter.model.ArchivePreview;
import com.company.supersetimporter.model.ImportRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
        } catch (IOException e) {
            throw new IllegalArgumentException(name + ": " + e.getMessage());
        }
        return storeBytes(bytes, name);
    }

    /**
     * Store an archive downloaded from a source Superset and return its preview.
     * The ZIP is validated and saved into the uploads directory exactly like a
     * manually uploaded file, so preview/compare/import work unchanged.
     */
    public ArchivePreview storeExported(byte[] bytes, String name) {
        if (name == null || !name.toLowerCase().endsWith(".zip")) {
            throw new IllegalArgumentException("not a .zip file: " + name);
        }
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("empty file: " + name);
        }
        return storeBytes(bytes, name);
    }

    private ArchivePreview storeBytes(byte[] bytes, String name) {
        try {
            ZipProcessor.validate(bytes, maxEntries, maxUncompressedBytes);
        } catch (IOException e) {
            throw new IllegalArgumentException(name + ": " + e.getMessage());
        }

        Parsed parsed;
        try {
            parsed = parse(bytes, true);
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
        Path file = uploadZipPath(uploadId);
        long size = fileSize(file);
        try {
            return analyzeParsed(uploadId, file.getFileName().toString(), size, parse(file, true));
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot parse archive: " + e.getMessage());
        }
    }

    public ArchiveData analyze(Path zip) {
        long size = fileSize(zip);
        try {
            return analyzeParsed("", zip.getFileName().toString(), size, parse(zip, true));
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot parse archive: " + e.getMessage());
        }
    }

    public ArchiveData analyzeBytes(byte[] zip) {
        try {
            return analyzeParsed("", "archive.zip", zip.length, parse(zip, true));
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot parse archive: " + e.getMessage());
        }
    }

    private static long fileSize(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0;
        }
    }

    private ArchiveData analyzeParsed(String uploadId, String fileName, long size, Parsed parsed) {
        ArchivePreview preview = toPreview(uploadId, fileName, size, parsed);
        return new ArchiveData(preview, parsed.rawDashboards, parsed.rawCharts,
                parsed.rawDatasets, parsed.rawDatabases);
    }

    /** Human-readable title of the main objects in a filtered archive (for history/log). */
    public String targetName(byte[] zip) {
        try {
            return targetNameOf(parse(zip, false));
        } catch (Exception e) {
            return null;
        }
    }

    public String targetName(Path zip) {
        try {
            return targetNameOf(parse(zip, false));
        } catch (Exception e) {
            return null;
        }
    }

    private static String targetNameOf(Parsed p) {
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
    }

    public record Uploaded(String uploadId, String fileName, byte[] bytes) {
    }

    /** Path to the stored ZIP for an already uploaded archive. */
    public Path uploadZipPath(String uploadId) {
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
            return file;
        } catch (IOException e) {
            throw new RuntimeException("cannot read upload: " + e.getMessage(), e);
        }
    }

    /** Load a previously uploaded archive by uploadId. */
    public Uploaded loadUpload(String uploadId) {
        Path file = uploadZipPath(uploadId);
        try {
            return new Uploaded(uploadId, file.getFileName().toString(), Files.readAllBytes(file));
        } catch (IOException e) {
            throw new RuntimeException("cannot read upload: " + e.getMessage(), e);
        }
    }

    /**
     * Keep a copy of the original (unfiltered) uploaded ZIP next to the job's
     * filtered archive so the job can later be reused with other settings.
     * Stored in a subfolder so retry/import only see the filtered ZIP at the top level.
     */
    public void storeSourceArchive(Path jobDir, Path sourceZip) throws IOException {
        Path sourceDir = jobDir.resolve("source");
        Files.createDirectories(sourceDir);
        Files.copy(sourceZip, sourceDir.resolve(sourceZip.getFileName()), StandardCopyOption.REPLACE_EXISTING);
    }

    /** Restore a saved original archive as a fresh upload and return its preview. */
    public ArchivePreview restoreUpload(Path sourceZip) {
        String name = sourceZip.getFileName().toString();
        if (!name.toLowerCase().endsWith(".zip")) {
            throw new IllegalArgumentException("not a .zip file: " + name);
        }
        long size;
        Parsed parsed;
        try {
            size = Files.size(sourceZip);
            ZipProcessor.validate(sourceZip, maxEntries, maxUncompressedBytes);
            parsed = parse(sourceZip, true);
        } catch (Exception e) {
            throw new IllegalArgumentException(name + ": cannot read archived original: " + e.getMessage(), e);
        }
        String uploadId = UUID.randomUUID().toString();
        Path dir = uploadsDir.resolve(uploadId);
        try {
            Files.createDirectories(dir);
            Files.copy(sourceZip, dir.resolve(sanitize(name)), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new RuntimeException("cannot store upload: " + e.getMessage(), e);
        }
        return toPreview(uploadId, name, size, parsed);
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
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        writeFiltered(zip, endpoint, removeDb, syncColumns, syncMetrics, selection, datasetTargets, bos);
        return bos.toByteArray();
    }

    private void writeFiltered(byte[] zip, String endpoint, boolean removeDb,
                               boolean syncColumns, boolean syncMetrics,
                               ImportRequest.Selection selection,
                               Map<String, DatasetTarget> datasetTargets,
                               OutputStream out) throws IOException {
        Parsed p = parse(new ByteArrayInputStream(zip), false);
        FilterPlan plan = planFilter(p, endpoint, removeDb, selection, datasetTargets);
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zip))) {
            writeFilteredEntries(p, zin, plan, out);
        }
    }

    private void writeFiltered(Path sourceZip, String endpoint, boolean removeDb,
                               boolean syncColumns, boolean syncMetrics,
                               ImportRequest.Selection selection,
                               Map<String, DatasetTarget> datasetTargets,
                               OutputStream out) throws IOException {
        Parsed p = parse(sourceZip, false);
        FilterPlan plan = planFilter(p, endpoint, removeDb, selection, datasetTargets);
        try (ZipInputStream zin = new ZipInputStream(Files.newInputStream(sourceZip))) {
            writeFilteredEntries(p, zin, plan, out);
        }
    }

    private record FilterPlan(String endpoint, Set<String> dashboards, Set<String> charts,
                              Set<String> datasets, Set<String> databases,
                              Set<String> dropArchiveDb,
                              Map<String, DatasetTarget> remaps) {
    }

    private FilterPlan planFilter(Parsed p, String endpoint, boolean removeDb,
                                  ImportRequest.Selection selection,
                                  Map<String, DatasetTarget> datasetTargets) {
        String ep = endpoint == null ? "assets" : endpoint;
        ArchivePreview preview = toPreview("", "", 0, p);
        SelectionResolver.Sets sets = SelectionResolver.resolve(preview, ep, removeDb, selection);
        if (sets.dashboards().isEmpty() && sets.charts().isEmpty()
                && sets.datasets().isEmpty() && sets.databases().isEmpty()) {
            throw new IllegalArgumentException("nothing selected for archive");
        }
        Map<String, DatasetTarget> remaps = datasetTargets == null ? Map.of() : datasetTargets;

        // Original archive database files that only served datasets re-attached to
        // another (already existing on the target) database must not be imported.
        Set<String> movedFromDb = new HashSet<>();
        Set<String> stillUsedArchiveDb = new HashSet<>();
        for (DatasetRaw ds : p.datasets.values()) {
            if (ds.uuid == null || !sets.datasets().contains(ds.uuid) || ds.databaseUuid == null) {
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
        return new FilterPlan(ep, sets.dashboards(), sets.charts(), sets.datasets(), sets.databases(),
                dropArchiveDb, remaps);
    }

    private void writeFilteredEntries(Parsed p, ZipInputStream zin, FilterPlan plan,
                                      OutputStream out) throws IOException {
        byte[] buf = new byte[8192];
        try (ZipOutputStream zout = new ZipOutputStream(out)) {
            String root = p.rootName;
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    zin.closeEntry();
                    continue;
                }
                String rel = stripFirst(entry.getName());
                boolean include;
                if (rel.equals("metadata.yaml")) {
                    include = true;
                } else if (rel.startsWith("dashboards/")) {
                    RawUuid raw = p.rawByFile.get(rel);
                    include = raw != null && raw.uuid != null && plan.dashboards().contains(raw.uuid);
                } else if (rel.startsWith("charts/")) {
                    RawUuid raw = p.rawByFile.get(rel);
                    include = raw != null && raw.uuid != null && plan.charts().contains(raw.uuid);
                } else if (rel.startsWith("datasets/")) {
                    RawUuid raw = p.rawByFile.get(rel);
                    include = raw != null && raw.uuid != null && plan.datasets().contains(raw.uuid);
                } else if (rel.startsWith("databases/")) {
                    RawUuid raw = p.rawByFile.get(rel);
                    include = raw != null && raw.uuid != null && plan.databases().contains(raw.uuid)
                            && !plan.dropArchiveDb().contains(raw.uuid);
                } else if (rel.startsWith("themes/")) {
                    include = "assets".equals(plan.endpoint());
                } else {
                    include = false;
                }
                if (!include) {
                    zin.closeEntry();
                    continue;
                }
                zout.putNextEntry(new ZipEntry(root + "/" + rel));
                if (rel.equals("metadata.yaml")) {
                    byte[] content = readEntryBytes(zin, buf);
                    byte[] transformed = transformMetadata(
                            new String(content, StandardCharsets.UTF_8), plan.endpoint())
                            .getBytes(StandardCharsets.UTF_8);
                    zout.write(transformed);
                } else if (rel.startsWith("datasets/")) {
                    RawUuid raw = p.rawByFile.get(rel);
                    DatasetTarget target = raw != null && raw.uuid != null
                            ? plan.remaps().get(raw.uuid) : null;
                    if (target != null) {
                        byte[] content = readEntryBytes(zin, buf);
                        zout.write(rewriteDatasetTarget(content, target));
                    } else {
                        zin.transferTo(zout);
                    }
                } else {
                    zin.transferTo(zout);
                }
                zout.closeEntry();
                zin.closeEntry();
            }
        }
    }

    private static byte[] readEntryBytes(ZipInputStream zin, byte[] buf) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int r;
        while ((r = zin.read(buf)) > 0) {
            out.write(buf, 0, r);
        }
        return out.toByteArray();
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

    private static Yaml safeYaml() {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(10_000_000);
        options.setMaxAliasesForCollections(50);
        options.setNestingDepthLimit(50);
        return new Yaml(new SafeConstructor(options));
    }

    @SuppressWarnings("unchecked")
    private static byte[] rewriteDatasetTarget(byte[] content, DatasetTarget target) throws IOException {
        try {
            Yaml yaml = safeYaml();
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

    private Parsed parse(byte[] zip, boolean keepRaw) throws IOException {
        return parse(new ByteArrayInputStream(zip), keepRaw);
    }

    private Parsed parse(Path zip, boolean keepRaw) throws IOException {
        try (InputStream in = Files.newInputStream(zip)) {
            return parse(in, keepRaw);
        }
    }

    private Parsed parse(InputStream source, boolean keepRaw) throws IOException {
        Parsed p = new Parsed();
        boolean rootSet = false;
        byte[] buf = new byte[8192];
        try (ZipInputStream zin = new ZipInputStream(source)) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName();
                ZipProcessor.validateEntryName(name);
                if (!rootSet && name.contains("/")) {
                    p.rootName = name.substring(0, name.indexOf('/'));
                    rootSet = true;
                }
                if (!entry.isDirectory()) {
                    String rel = stripFirst(name);
                    if (rel.endsWith(".yaml") || rel.endsWith(".yml")) {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        int r;
                        while ((r = zin.read(buf)) > 0) {
                            out.write(buf, 0, r);
                        }
                        try {
                            Object loaded = safeYaml().load(new String(out.toByteArray(), StandardCharsets.UTF_8));
                            if (loaded instanceof Map<?, ?> m) {
                                registerYaml(p, rel, m, keepRaw);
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
    private void registerYaml(Parsed p, String rel, Map<?, ?> rawMap, boolean keepRaw) {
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
            if (keepRaw && uuid != null) {
                p.rawDashboards.put(uuid, m);
            }
        } else if (rel.startsWith("charts/")) {
            String uuid = str(m.get("uuid"));
            p.charts.put(uuid, new ChartRaw(uuid, str(m.get("slice_name")),
                    str(m.get("viz_type")), str(m.get("dataset_uuid"))));
            p.rawByFile.put(rel, new RawUuid(uuid));
            if (keepRaw && uuid != null) {
                p.rawCharts.put(uuid, m);
            }
        } else if (rel.startsWith("datasets/")) {
            String uuid = str(m.get("uuid"));
            p.datasets.put(uuid, new DatasetRaw(uuid, str(m.get("table_name")),
                    str(m.get("schema")), str(m.get("catalog")), str(m.get("database_uuid"))));
            p.rawByFile.put(rel, new RawUuid(uuid));
            if (keepRaw && uuid != null) {
                p.rawDatasets.put(uuid, m);
            }
        } else if (rel.startsWith("databases/")) {
            String uuid = str(m.get("uuid"));
            p.databases.put(uuid, new DatabaseRaw(uuid, str(m.get("database_name"))));
            p.rawByFile.put(rel, new RawUuid(uuid));
            if (keepRaw && uuid != null) {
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

    public record JobArchive(Path dir, Path zipFile) {
    }

    /**
     * Build the filtered archive straight from an uploaded ZIP into the job folder
     * (streamed to disk, without keeping the filtered bytes in memory).
     */
    public JobArchive createJobArchiveFrom(String jobId, String fileName, Path sourceZip,
                                           String endpoint, boolean removeDb,
                                           boolean syncColumns, boolean syncMetrics,
                                           ImportRequest.Selection selection,
                                           Map<String, DatasetTarget> datasetTargets) throws IOException {
        Path dir = uploadsDir.resolve(jobId);
        Files.createDirectories(dir);
        Path target = dir.resolve(sanitize(fileName));
        try (OutputStream out = Files.newOutputStream(target)) {
            writeFiltered(sourceZip, endpoint, removeDb, syncColumns, syncMetrics,
                    selection, datasetTargets, out);
        }
        return new JobArchive(dir, target);
    }

    public Path getUploadsDir() {
        return uploadsDir;
    }
}
