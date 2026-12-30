package com.company.supersetimporter.service;

import com.company.supersetimporter.model.ArchivePreview;
import com.company.supersetimporter.model.ImportRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Compares archive entities with the current state on the target Superset and
 * returns only a status per entity: NEW, SAME or CHANGED.
 */
@Service
public class CompareService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> VOLATILE_CHART_PARAM_KEYS = Set.of("slice_id", "datasource", "dashboards");

    private final ArchiveService archiveService;
    private final java.time.Duration connectTimeout;
    private final java.time.Duration requestTimeout;
    private final java.util.concurrent.Semaphore compareSlots;

    public CompareService(ArchiveService archiveService,
                          @Value("${importer.compare-connect-timeout-seconds:10}") int connectTimeoutSeconds,
                          @Value("${importer.compare-timeout-seconds:60}") int requestTimeoutSeconds,
                          @Value("${importer.compare-max-concurrent:4}") int maxConcurrent) {
        this.archiveService = archiveService;
        this.connectTimeout = java.time.Duration.ofSeconds(Math.max(1, connectTimeoutSeconds));
        this.requestTimeout = java.time.Duration.ofSeconds(Math.max(1, requestTimeoutSeconds));
        this.compareSlots = new java.util.concurrent.Semaphore(Math.max(1, maxConcurrent));
    }

    private SupersetClient newClient() {
        return new SupersetClient(connectTimeout, requestTimeout);
    }

    private void acquireCompareSlot() {
        if (!compareSlots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "too many parallel compare requests, try again later");
        }
    }

    public List<Map<String, Object>> compare(String baseUrl, String username, String password,
                                             List<ImportRequest.ArchiveSpec> specs) {
        acquireCompareSlot();
        try {
            try {
                SupersetClient client = newClient();
                String token = client.login(baseUrl, username, password);
                List<Map<String, Object>> results = new ArrayList<>();

                for (ImportRequest.ArchiveSpec spec : specs) {
                    if (spec == null || spec.uploadId == null || spec.uploadId.isBlank()) {
                        throw new IllegalArgumentException("uploadId is required for every archive");
                    }
                    String endpoint = spec.endpoint == null ? "assets" : spec.endpoint;
                    boolean removeDb = "assets".equals(endpoint) && spec.removeDb;
                    ArchiveService.ArchiveData data = archiveService.analyze(spec.uploadId);
                    SelectionResolver.Sets sets = SelectionResolver.resolve(
                            data.preview(), endpoint, removeDb, spec.selection);
                    Map<String, ImportRequest.DatabaseOverride> dbOverrides =
                            "assets".equals(endpoint) && spec.dbOverrides != null
                                    ? spec.dbOverrides : Map.of();
                    results.addAll(compareSets(client, baseUrl, token, spec.uploadId, data, sets,
                            spec.remapDb && "assets".equals(endpoint), dbOverrides));
                }
                return results;
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException("compare failed: "
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        } finally {
            compareSlots.release();
        }
    }

    /** List target Superset databases (uuid/name/backend only) for the UI picker. */
    public List<Map<String, String>> listDatabases(String baseUrl, String username, String password) {
        acquireCompareSlot();
        try {
            try {
                SupersetClient client = newClient();
                String token = client.login(baseUrl, username, password);
                return client.listDatabases(baseUrl, token);
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException("database list failed: "
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        } finally {
            compareSlots.release();
        }
    }

    private record ServerDataset(String databaseUuid, String catalog, String schema) {
    }

    static ImportRequest.DatabaseOverride databaseOverrideFor(
            Map<String, ImportRequest.DatabaseOverride> overrides, Map<String, Object> archive) {
        if (overrides == null || overrides.isEmpty() || archive == null) {
            return null;
        }
        Object raw = archive.get("database_uuid");
        if (raw == null) {
            return null;
        }
        String sourceDb = String.valueOf(raw).trim();
        if (sourceDb.isEmpty()) {
            return null;
        }
        return overrides.get(sourceDb);
    }

    /**
     * Resolve which datasets need their database/catalog/schema rewritten before
     * import. Handles both:
     * <ul>
     *   <li>explicit user-chosen database overrides for any selected dataset (new or
     *       existing), keyed by the archive's source database UUID;</li>
     *   <li>legacy auto-remap of existing datasets that already live in another DB
     *       on the target server (Superset cannot move an existing dataset).</li>
     * </ul>
     *
     * @return uploadId -> (datasetUuid -> target DB/catalog/schema); only datasets
     *         that actually change are included
     */
    public Map<String, Map<String, ArchiveService.DatasetTarget>> resolveDatasetRemaps(
            String baseUrl, String username, String password, List<ImportRequest.ArchiveSpec> specs) {
        Map<String, Map<String, ArchiveService.DatasetTarget>> result = new LinkedHashMap<>();
        if (specs == null || specs.isEmpty()) {
            return result;
        }
        acquireCompareSlot();
        try {
            try {
                SupersetClient client = newClient();
                String token = client.login(baseUrl, username, password);
                Map<String, ServerDataset> serverCache = new LinkedHashMap<>();
                for (ImportRequest.ArchiveSpec spec : specs) {
                    if (spec == null || spec.uploadId == null || spec.uploadId.isBlank()) {
                        continue;
                    }
                    String endpoint = spec.endpoint == null ? "assets" : spec.endpoint;
                    if (!"assets".equals(endpoint)) {
                        continue;
                    }
                    boolean removeDb = spec.removeDb;
                    Map<String, ImportRequest.DatabaseOverride> overrides =
                            spec.dbOverrides == null ? Map.of() : spec.dbOverrides;
                    ArchiveService.ArchiveData data = archiveService.analyze(spec.uploadId);
                    SelectionResolver.Sets sets = SelectionResolver.resolve(
                            data.preview(), endpoint, removeDb, spec.selection);
                    Map<String, ArchiveService.DatasetTarget> remap = new LinkedHashMap<>();
                    for (String uuid : sets.datasets()) {
                        Map<String, Object> archive = data.datasets().get(uuid);
                        String archiveDb = archive != null && archive.get("database_uuid") != null
                                ? String.valueOf(archive.get("database_uuid")).trim() : "";
                        String archiveCatalog = archive == null ? null : textValue(archive.get("catalog"));
                        String archiveSchema = archive == null ? null : textValue(archive.get("schema"));

                        ServerDataset srv;
                        if (serverCache.containsKey(uuid)) {
                            srv = serverCache.get(uuid);
                        } else {
                            Long id = client.findIdByUuid(baseUrl, token, "dataset", uuid);
                            JsonNode node = id == null ? null
                                    : client.getById(baseUrl, token, "dataset", id);
                            srv = node == null ? null : new ServerDataset(
                                    resolveDatasetDatabaseUuid(client, baseUrl, token, node),
                                    text(node, "catalog"), text(node, "schema"));
                            serverCache.put(uuid, srv);
                        }

                        ImportRequest.DatabaseOverride explicit =
                                databaseOverrideFor(overrides, archive);
                        ArchiveService.DatasetTarget target = null;
                        if (explicit != null) {
                            String targetDb = trimToNull(explicit.databaseUuid);
                            if (targetDb == null) {
                                throw new IllegalArgumentException("database override for source database "
                                        + archiveDb + " has no target database UUID (dataset " + uuid + ")");
                            }
                            if (client.findIdByUuid(baseUrl, token, "database", targetDb) == null) {
                                throw new IllegalArgumentException("target server has no database with UUID "
                                        + targetDb + " selected for source database " + archiveDb
                                        + " (dataset " + uuid + ")");
                            }
                            if (srv != null && srv.databaseUuid() != null
                                    && !srv.databaseUuid().isBlank()
                                    && !srv.databaseUuid().equalsIgnoreCase(targetDb)) {
                                throw new IllegalArgumentException("dataset " + uuid
                                        + " already exists on the target server in database "
                                        + srv.databaseUuid()
                                        + "; moving an existing dataset to another database is not supported"
                                        + " by Superset import");
                            }
                            String overrideCatalog = trimToNull(explicit.catalog);
                            String overrideSchema = trimToNull(explicit.schema);
                            String catalog;
                            String schema;
                            if (srv != null) {
                                catalog = overrideCatalog != null ? overrideCatalog : srv.catalog();
                                schema = overrideSchema != null ? overrideSchema : srv.schema();
                            } else if (sameDb(targetDb, archiveDb)) {
                                catalog = overrideCatalog != null ? overrideCatalog : archiveCatalog;
                                schema = overrideSchema != null ? overrideSchema : archiveSchema;
                            } else {
                                // catalog/schema are relative to the database: when moving a new
                                // dataset to another DB, stale archive values would point at a
                                // nonexistent catalog/schema on the target. Empty means default.
                                catalog = overrideCatalog;
                                schema = overrideSchema;
                            }
                            if (!sameDb(targetDb, archiveDb)
                                    || !sameText(catalog, archiveCatalog)
                                    || !sameText(schema, archiveSchema)) {
                                target = new ArchiveService.DatasetTarget(targetDb, catalog, schema);
                            }
                        } else if (srv != null && datasetInDifferentDatabase(archive, srv.databaseUuid())) {
                            if (!spec.remapDb) {
                                throw new IllegalArgumentException("dataset " + uuid
                                        + " already exists on the target server in another database ("
                                        + srv.databaseUuid() + "); "
                                        + "enable dataset remap to the target database");
                            }
                            target = new ArchiveService.DatasetTarget(srv.databaseUuid(),
                                    srv.catalog(), srv.schema());
                        } else if (removeDb && explicit == null) {
                            // sparse import: the database referenced by the dataset must already exist
                            if (archiveDb != null && !archiveDb.isBlank()
                                    && client.findIdByUuid(baseUrl, token, "database", archiveDb) == null) {
                                throw new IllegalArgumentException("target server has no database with UUID "
                                        + archiveDb + " required by dataset " + uuid
                                        + " (enable database import or fix the archive)");
                            }
                        }
                        if (target != null) {
                            remap.put(uuid, target);
                        }
                    }
                    result.put(spec.uploadId, remap);
                }
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException("dataset remap failed: "
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
            return result;
        } finally {
            compareSlots.release();
        }
    }

    private static String textValue(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static boolean sameDb(String a, String b) {
        String x = a == null ? "" : a.trim();
        String y = b == null ? "" : b.trim();
        return x.equalsIgnoreCase(y);
    }

    private static boolean sameText(String a, String b) {
        return normStr(a).equals(normStr(b));
    }

    private static String resolveDatasetDatabaseUuid(SupersetClient client, String baseUrl, String token,
                                                     JsonNode srv) throws Exception {
        String uuid = text(srv.path("database"), "uuid");
        if (uuid != null && !uuid.isBlank()) {
            return uuid;
        }
        uuid = text(srv, "database_uuid");
        if (uuid != null && !uuid.isBlank()) {
            return uuid;
        }
        JsonNode dbId = srv.path("database").path("id");
        if ((dbId.isMissingNode() || dbId.isNull()) && srv.has("database_id")) {
            dbId = srv.path("database_id");
        }
        if (!dbId.isMissingNode() && !dbId.isNull()) {
            JsonNode database = client.getById(baseUrl, token, "database", dbId.asLong());
            if (database != null) {
                return text(database, "uuid");
            }
        }
        return null;
    }

    static boolean datasetInDifferentDatabase(Map<String, Object> archive, String serverDbUuid) {
        if (archive == null || serverDbUuid == null || serverDbUuid.isBlank()) {
            return false;
        }
        Object raw = archive.get("database_uuid");
        if (raw == null) {
            return false;
        }
        String archiveDb = String.valueOf(raw).trim();
        return !archiveDb.isEmpty() && !archiveDb.equalsIgnoreCase(serverDbUuid.trim());
    }

    static Map<String, Object> remapArchiveDataset(Map<String, Object> archive, JsonNode srv,
                                                   String serverDbUuid) {
        Map<String, Object> copy = new LinkedHashMap<>(archive);
        if (serverDbUuid != null && !serverDbUuid.isBlank()) {
            copy.put("database_uuid", serverDbUuid);
        }
        copy.put("catalog", text(srv, "catalog"));
        copy.put("schema", text(srv, "schema"));
        return copy;
    }

    static Map<String, Object> applyExplicitDatabaseOverride(Map<String, Object> archive,
                                                             ImportRequest.DatabaseOverride override,
                                                             JsonNode srv) {
        Map<String, Object> copy = new LinkedHashMap<>(archive);
        String targetDb = trimToNull(override.databaseUuid);
        String archiveDb = archive == null ? null : textValue(archive.get("database_uuid"));
        String overrideCatalog = trimToNull(override.catalog);
        String overrideSchema = trimToNull(override.schema);
        copy.put("database_uuid", targetDb);
        if (srv != null) {
            copy.put("catalog", overrideCatalog != null ? overrideCatalog : text(srv, "catalog"));
            copy.put("schema", overrideSchema != null ? overrideSchema : text(srv, "schema"));
        } else if (!sameDb(targetDb, archiveDb)) {
            copy.put("catalog", overrideCatalog);
            copy.put("schema", overrideSchema);
        } else {
            if (overrideCatalog != null) {
                copy.put("catalog", overrideCatalog);
            }
            if (overrideSchema != null) {
                copy.put("schema", overrideSchema);
            }
        }
        return copy;
    }

    /**
     * Compare entities contained in an already filtered ZIP (used for logging
     * before import). Only the entities affected by the endpoint are compared.
     */
    public List<Map<String, Object>> compareZip(SupersetClient client, String baseUrl, String token,
                                                byte[] zip, String endpoint) {
        return compareZip(client, baseUrl, token, archiveService.analyzeBytes(zip), endpoint);
    }

    public List<Map<String, Object>> compareZip(SupersetClient client, String baseUrl, String token,
                                                java.nio.file.Path zip, String endpoint) {
        return compareZip(client, baseUrl, token, archiveService.analyze(zip), endpoint);
    }

    private List<Map<String, Object>> compareZip(SupersetClient client, String baseUrl, String token,
                                                 ArchiveService.ArchiveData data, String endpoint) {
        ArchivePreview p = data.preview();
        String ep = endpoint == null ? "assets" : endpoint;
        Set<String> dash = new HashSet<>();
        Set<String> charts = new HashSet<>();
        Set<String> datasets = new HashSet<>();
        Set<String> dbs = new HashSet<>();
        switch (ep) {
            case "dashboard", "dashboard_only" -> p.dashboards().forEach(d -> dash.add(d.uuid()));
            case "chart" -> p.charts().forEach(c -> charts.add(c.uuid()));
            case "dataset" -> p.datasets().forEach(d -> datasets.add(d.uuid()));
            case "database" -> p.databases().forEach(d -> dbs.add(d.uuid()));
            default -> {
                p.dashboards().forEach(d -> dash.add(d.uuid()));
                p.charts().forEach(c -> charts.add(c.uuid()));
                p.datasets().forEach(d -> datasets.add(d.uuid()));
                p.databases().forEach(d -> dbs.add(d.uuid()));
            }
        }
        return compareSets(client, baseUrl, token, "", data,
                new SelectionResolver.Sets(dash, charts, datasets, dbs), false, Map.of());
    }

    private List<Map<String, Object>> compareSets(SupersetClient client, String baseUrl, String token,
                                                  String uploadId, ArchiveService.ArchiveData data,
                                                  SelectionResolver.Sets sets, boolean remapDb,
                                                  Map<String, ImportRequest.DatabaseOverride> dbOverrides) {
        try {
            ArchivePreview p = data.preview();
            List<Map<String, Object>> results = new ArrayList<>();

            Map<String, String> chartNames = new LinkedHashMap<>();
            p.charts().forEach(c -> chartNames.put(c.uuid(), c.name()));
            Map<String, String> datasetNames = new LinkedHashMap<>();
            p.datasets().forEach(d -> datasetNames.put(d.uuid(), d.tableName()));
            Map<String, String> dbNames = new LinkedHashMap<>();
            p.databases().forEach(d -> dbNames.put(d.uuid(), d.name()));
            Map<String, String> dashNames = new LinkedHashMap<>();
            p.dashboards().forEach(d -> dashNames.put(d.uuid(), d.title()));

            // dashboards
            for (String uuid : sets.dashboards()) {
                Map<String, Object> archive = data.dashboards().get(uuid);
                Long id = client.findIdByUuid(baseUrl, token, "dashboard", uuid);
                String status;
                List<String> details = new ArrayList<>();
                if (id == null) {
                    status = "NEW";
                } else {
                    JsonNode srv = client.getById(baseUrl, token, "dashboard", id);
                    if (srv == null) {
                        status = "CHANGED";
                        details.add("missing");
                    } else {
                        Map<String, String> datasetIds = resolveDatasetIds(client, baseUrl, token, srv);
                        details = dashboardChangedFields(archive, srv, datasetIds);
                        status = details.isEmpty() ? "SAME" : "CHANGED";
                    }
                }
                results.add(result(uploadId, "dashboard", uuid, dashNames.get(uuid), status, details));
            }

            // charts
            for (String uuid : sets.charts()) {
                Map<String, Object> archive = data.charts().get(uuid);
                JsonNode srv = client.getByUuid(baseUrl, token, "chart", uuid);
                String status;
                List<String> details = new ArrayList<>();
                if (srv == null) {
                    status = "NEW";
                } else {
                    details = chartChangedFields(archive, srv);
                    status = details.isEmpty() ? "SAME" : "CHANGED";
                }
                results.add(result(uploadId, "chart", uuid, chartNames.get(uuid), status, details));
            }

            // datasets
            for (String uuid : sets.datasets()) {
                Map<String, Object> archive = data.datasets().get(uuid);
                ImportRequest.DatabaseOverride explicit = databaseOverrideFor(dbOverrides, archive);
                String explicitTargetDb = explicit == null ? null : trimToNull(explicit.databaseUuid);
                if (explicit != null) {
                    if (explicitTargetDb == null) {
                        throw new IllegalArgumentException("database override has no target database UUID");
                    }
                    if (client.findIdByUuid(baseUrl, token, "database", explicitTargetDb) == null) {
                        throw new IllegalArgumentException("target server has no database with UUID "
                                + explicitTargetDb + " selected for dataset " + uuid);
                    }
                }
                Long id = client.findIdByUuid(baseUrl, token, "dataset", uuid);
                String status;
                List<String> details = new ArrayList<>();
                if (id == null) {
                    status = "NEW";
                } else {
                    JsonNode srv = client.getById(baseUrl, token, "dataset", id);
                    if (srv == null) {
                        status = "CHANGED";
                        details.add("missing");
                    } else {
                        String serverDb = resolveDatasetDatabaseUuid(client, baseUrl, token, srv);
                        Map<String, Object> effective = archive;
                        if (explicit != null) {
                            effective = applyExplicitDatabaseOverride(archive, explicit, srv);
                        } else if (remapDb && datasetInDifferentDatabase(archive, serverDb)) {
                            effective = remapArchiveDataset(archive, srv, serverDb);
                        }
                        details = datasetChangedFields(effective, srv);
                        if (explicit == null && !remapDb && datasetInDifferentDatabase(archive, serverDb)
                                && !details.contains("database")) {
                            details.add("database");
                        }
                        status = details.isEmpty() ? "SAME" : "CHANGED";
                    }
                }
                results.add(result(uploadId, "dataset", uuid, datasetNames.get(uuid), status, details));
            }

            // databases
            for (String uuid : sets.databases()) {
                Map<String, Object> archive = data.databases().get(uuid);
                Long id = client.findIdByUuid(baseUrl, token, "database", uuid);
                String status;
                List<String> details = new ArrayList<>();
                if (id == null) {
                    status = "NEW";
                } else {
                    JsonNode srv = client.getById(baseUrl, token, "database", id);
                    if (srv == null) {
                        status = "CHANGED";
                        details.add("missing");
                    } else {
                        details = databaseChangedFields(archive, srv);
                        status = details.isEmpty() ? "SAME" : "CHANGED";
                    }
                }
                results.add(result(uploadId, "database", uuid, dbNames.get(uuid), status, details));
            }
            return results;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("compare failed: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /**
     * Pre-flight check for {@code dashboard_only}: charts/datasets referenced by
     * the selected dashboards must already exist on the target server.
     */
    public void validateDashboardOnly(String baseUrl, String username, String password,
                                      List<ImportRequest.ArchiveSpec> specs) {
        List<ImportRequest.ArchiveSpec> relevant = new ArrayList<>();
        if (specs != null) {
            for (ImportRequest.ArchiveSpec s : specs) {
                if (s != null && "dashboard_only".equals(s.endpoint)) {
                    relevant.add(s);
                }
            }
        }
        if (relevant.isEmpty()) {
            return;
        }
        acquireCompareSlot();
        try {
            try {
                SupersetClient client = newClient();
            String token = client.login(baseUrl, username, password);
            for (ImportRequest.ArchiveSpec spec : relevant) {
                ArchiveService.ArchiveData data = archiveService.analyze(spec.uploadId);
                ArchivePreview p = data.preview();
                java.util.Set<String> selectedDash = new HashSet<>();
                if (spec.selection != null && spec.selection.dashboards != null) {
                    selectedDash.addAll(spec.selection.dashboards);
                }
                if (selectedDash.isEmpty()) {
                    p.dashboards().forEach(d -> selectedDash.add(d.uuid()));
                }
                Map<String, String> chartDataset = new LinkedHashMap<>();
                p.charts().forEach(c -> chartDataset.put(c.uuid(), c.datasetUuid()));
                java.util.Set<String> chartsToCheck = new HashSet<>();
                for (ArchivePreview.DashboardInfo d : p.dashboards()) {
                    if (selectedDash.contains(d.uuid())) {
                        chartsToCheck.addAll(d.chartUuids());
                    }
                }
                for (String cu : chartsToCheck) {
                    if (client.getByUuid(baseUrl, token, "chart", cu) == null) {
                        throw new IllegalArgumentException("dashboard references chart " + cu
                                + " which does not exist on the target server (use Assets mode to create it)");
                    }
                    String ds = chartDataset.get(cu);
                    if (ds != null && client.findIdByUuid(baseUrl, token, "dataset", ds) == null) {
                        throw new IllegalArgumentException("dashboard references dataset " + ds
                                + " which does not exist on the target server (use Assets mode to create it)");
                    }
                }

                // Datasets referenced by native filters (metadata.native_filter_configuration).
                java.util.Set<String> nativeFilterDatasets = new HashSet<>();
                for (ArchivePreview.DashboardInfo d : p.dashboards()) {
                    if (!selectedDash.contains(d.uuid())) {
                        continue;
                    }
                    Map<String, Object> raw = data.dashboards().get(d.uuid());
                    if (raw == null || !(raw.get("metadata") instanceof Map<?, ?> meta)) {
                        continue;
                    }
                    Object nfc = meta.get("native_filter_configuration");
                    if (!(nfc instanceof List<?> filters)) {
                        continue;
                    }
                    for (Object f : filters) {
                        if (!(f instanceof Map<?, ?> fm)
                                || !(fm.get("targets") instanceof List<?> targets)) {
                            continue;
                        }
                        for (Object t : targets) {
                            if (t instanceof Map<?, ?> tm && tm.get("datasetUuid") != null) {
                                nativeFilterDatasets.add(String.valueOf(tm.get("datasetUuid")));
                            }
                        }
                    }
                }
                for (String ds : nativeFilterDatasets) {
                    if (client.findIdByUuid(baseUrl, token, "dataset", ds) == null) {
                        throw new IllegalArgumentException("dashboard native filter references dataset " + ds
                                + " which does not exist on the target server (use Assets mode to create it)");
                    }
                }
            }
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException("validation failed: "
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        } finally {
            compareSlots.release();
        }
    }

    /** Resolve numeric datasetId values used in server dashboard native filters to dataset UUIDs. */
    private Map<String, String> resolveDatasetIds(SupersetClient client, String baseUrl,
                                                  String token, JsonNode dashboard) {
        Map<String, String> result = new LinkedHashMap<>();
        Object meta = parseJsonOrRaw(text(dashboard, "json_metadata"));
        if (!(meta instanceof Map<?, ?> m)) {
            return result;
        }
        Object filters = m.get("native_filter_configuration");
        if (!(filters instanceof List<?> list)) {
            return result;
        }
        for (Object f : list) {
            if (!(f instanceof Map<?, ?> filter)) {
                continue;
            }
            Object targets = filter.get("targets");
            if (!(targets instanceof List<?> tlist)) {
                continue;
            }
            for (Object t : tlist) {
                if (t instanceof Map<?, ?> target && target.get("datasetId") != null) {
                    Object rawId = target.get("datasetId");
                    String key = idKey(rawId);
                    if (result.containsKey(key)) {
                        continue;
                    }
                    try {
                        long id = Long.parseLong(String.valueOf(rawId).trim());
                        JsonNode ds = client.getById(baseUrl, token, "dataset", id);
                        if (ds != null && ds.hasNonNull("uuid")) {
                            result.put(key, ds.get("uuid").asText());
                        }
                    } catch (Exception ignored) {
                        // unresolved id: leave as-is in comparison
                    }
                }
            }
        }
        return result;
    }

    private Map<String, Object> result(String uploadId, String kind, String uuid, String name,
                                       String status, List<String> details) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("uploadId", uploadId);
        m.put("kind", kind);
        m.put("uuid", uuid);
        m.put("name", name);
        m.put("status", status);
        m.put("details", details == null ? List.of() : details);
        return m;
    }

    // ---------------------------------------------------------------------
    // Field comparison
    // ---------------------------------------------------------------------

    static List<String> dashboardChangedFields(Map<String, Object> a, JsonNode s) {
        return dashboardChangedFields(a, s, Map.of());
    }

    static List<String> dashboardChangedFields(Map<String, Object> a, JsonNode s,
                                               Map<String, String> serverDatasetIdToUuid) {
        List<String> changed = new ArrayList<>();
        if (a == null) {
            changed.add("archive");
            return changed;
        }
        if (!normStr(a.get("dashboard_title")).equals(normStr(text(s, "dashboard_title")))) {
            changed.add("dashboard_title");
        }
        if (!normStr(a.get("slug")).equals(normStr(text(s, "slug")))) {
            changed.add("slug");
        }
        if (normBool(a.get("published")) != normBool(text(s, "published"))) {
            changed.add("published");
        }
        if (!normStr(a.get("css")).equals(normStr(text(s, "css")))) {
            changed.add("css");
        }
        if (!normStr(a.get("certified_by")).equals(normStr(text(s, "certified_by")))) {
            changed.add("certified_by");
        }
        if (!normStr(a.get("certification_details"))
                .equals(normStr(text(s, "certification_details")))) {
            changed.add("certification_details");
        }
        Map<String, String> aIds = positionIdToUuid(a.get("position"));
        Object sPosition = parseJsonOrRaw(text(s, "position_json"));
        Map<String, String> sIds = positionIdToUuid(sPosition);
        // Numeric chart ids in metadata (e.g. chart_configuration.crossFilters.chartsInScope)
        // can be stale after imports (they may refer to the archive env ids while
        // position already has the target env ids). Resolve them using the ids of
        // both sides, keeping each side's own mapping when numeric ids collide.
        Map<String, String> aResolve = new LinkedHashMap<>(sIds);
        aResolve.putAll(aIds);
        Map<String, String> sResolve = new LinkedHashMap<>(aIds);
        sResolve.putAll(sIds);
        Map<String, String> datasetIds = serverDatasetIdToUuid == null ? Map.of() : serverDatasetIdToUuid;
        if (!canonical(normalizeDashboardMetadata(a.get("metadata"), aResolve, datasetIds))
                .equals(canonical(normalizeDashboardMetadata(
                        parseJsonOrRaw(text(s, "json_metadata")), sResolve, datasetIds)))) {
            changed.add("metadata");
        }
        if (!normalizePosition(a.get("position")).equals(normalizePosition(sPosition))) {
            changed.add("position");
        }
        return changed;
    }

    static boolean dashboardChanged(Map<String, Object> a, JsonNode s) {
        return !dashboardChangedFields(a, s).isEmpty();
    }

    static List<String> chartChangedFields(Map<String, Object> a, JsonNode s) {
        List<String> changed = new ArrayList<>();
        if (a == null) {
            changed.add("archive");
            return changed;
        }
        if (!normStr(a.get("slice_name")).equals(normStr(text(s, "slice_name")))) {
            changed.add("slice_name");
        }
        if (!normStr(a.get("viz_type")).equals(normStr(text(s, "viz_type")))) {
            changed.add("viz_type");
        }
        if (!normStr(a.get("description")).equals(normStr(text(s, "description")))) {
            changed.add("description");
        }
        Object aParams = stripParams(parseIfString(a.get("params")));
        Object sParams = stripParams(parseJsonOrRaw(text(s, "params")));
        if (!canonical(aParams).equals(canonical(sParams))) {
            changed.add("params");
        }
        Object aQc = normalizeQueryContext(a.get("query_context"));
        Object sQc = normalizeQueryContext(text(s, "query_context"));
        if (!canonical(aQc).equals(canonical(sQc))) {
            changed.add("query_context");
        }
        return changed;
    }

    static boolean chartChanged(Map<String, Object> a, JsonNode s) {
        return !chartChangedFields(a, s).isEmpty();
    }

    private static final List<String> DATASET_COLUMN_KEYS = List.of(
            "column_name", "description", "expression", "filterable", "groupby", "is_active",
            "is_dttm", "python_date_format", "type", "verbose_name", "advanced_data_type", "extra");

    private static final List<String> DATASET_METRIC_KEYS = List.of(
            "metric_name", "metric_type", "expression", "description", "d3format", "currency",
            "extra", "verbose_name", "warning_text");

    static List<String> datasetChangedFields(Map<String, Object> a, JsonNode s) {
        List<String> changed = new ArrayList<>();
        if (a == null) {
            changed.add("archive");
            return changed;
        }
        for (String f : List.of("table_name", "schema", "catalog", "sql", "main_dttm_col", "description")) {
            if (!normStr(a.get(f)).equals(normStr(text(s, f)))) {
                changed.add(f);
            }
        }
        Object aDb = a.get("database_uuid");
        String sDb = text(s.path("database"), "uuid");
        if (sDb == null || sDb.isBlank()) {
            sDb = text(s, "database_uuid");
        }
        if (aDb != null && sDb != null && !sDb.isBlank()) {
            String archiveDb = String.valueOf(aDb).trim();
            if (!archiveDb.isEmpty() && !archiveDb.equalsIgnoreCase(sDb.trim())) {
                changed.add("database");
            }
        }
        if (normBool(a.get("filter_select_enabled")) != normBool(text(s, "filter_select_enabled"))) {
            changed.add("filter_select_enabled");
        }
        for (String f : List.of("default_endpoint", "cache_timeout", "offset", "fetch_values_predicate")) {
            if (!normStr(a.get(f)).equals(normStr(text(s, f)))) {
                changed.add(f);
            }
        }
        Object aCols = normalizeList(a.get("columns"), DATASET_COLUMN_KEYS, "column_name");
        Object sCols = normalizeList(parseJsonOrRaw(text(s, "columns")), DATASET_COLUMN_KEYS, "column_name");
        if (!canonical(aCols).equals(canonical(sCols))) {
            changed.add("columns");
        }
        Object aMetrics = normalizeList(a.get("metrics"), DATASET_METRIC_KEYS, "metric_name");
        Object sMetrics = normalizeList(parseJsonOrRaw(text(s, "metrics")), DATASET_METRIC_KEYS, "metric_name");
        if (!canonical(aMetrics).equals(canonical(sMetrics))) {
            changed.add("metrics");
        }
        Object aExtra = normalizeJsonField(a.get("extra"));
        Object sExtra = normalizeJsonField(text(s, "extra"));
        if (!canonical(aExtra).equals(canonical(sExtra))) {
            changed.add("extra");
        }
        return changed;
    }

    private static Object normalizeList(Object value, List<String> keys, String sortKey) {
        Object parsed = value instanceof String s ? parseJsonOrRaw(s) : value;
        if (!(parsed instanceof List<?> list)) {
            return parsed;
        }
        List<Object> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                out.add(o);
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            for (String k : keys) {
                row.put(k, m.get(k));
            }
            out.add(row);
        }
        out.sort((x, y) -> {
            String sx = x instanceof Map<?, ?> m ? String.valueOf(m.get(sortKey)) : "";
            String sy = y instanceof Map<?, ?> m ? String.valueOf(m.get(sortKey)) : "";
            return sx.compareTo(sy);
        });
        return out;
    }

    private static Object normalizeJsonField(Object value) {
        Object parsed = value instanceof String s ? parseJsonOrRaw(s) : value;
        if (parsed instanceof Map<?, ?> m && m.isEmpty()) {
            return null;
        }
        if (parsed instanceof String s && s.isBlank()) {
            return null;
        }
        return parsed;
    }

    static boolean datasetChanged(Map<String, Object> a, JsonNode s) {
        return !datasetChangedFields(a, s).isEmpty();
    }

    static List<String> databaseChangedFields(Map<String, Object> a, JsonNode s) {
        List<String> changed = new ArrayList<>();
        if (a == null) {
            changed.add("archive");
            return changed;
        }
        if (!normStr(a.get("database_name")).equals(normStr(text(s, "database_name")))) {
            changed.add("database_name");
        }
        for (String f : List.of("expose_in_sqllab", "allow_run_async", "allow_ctas", "allow_cvas",
                "allow_dml", "allow_file_upload", "impersonate_user")) {
            if (normBool(a.get(f)) != normBool(text(s, f))) {
                changed.add(f);
            }
        }
        if (!normStr(a.get("cache_timeout")).equals(normStr(text(s, "cache_timeout")))) {
            changed.add("cache_timeout");
        }
        return changed;
    }

    static boolean databaseChanged(Map<String, Object> a, JsonNode s) {
        return !databaseChangedFields(a, s).isEmpty();
    }

    // ---------------------------------------------------------------------
    // Normalization helpers
    // ---------------------------------------------------------------------

    private static String text(JsonNode n, String field) {
        if (n == null || !n.has(field) || n.get(field).isNull()) {
            return null;
        }
        JsonNode v = n.get(field);
        return v.isTextual() ? v.asText() : v.toString();
    }

    private static String normStr(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static boolean normBool(Object o) {
        if (o == null) {
            return false;
        }
        if (o instanceof Boolean b) {
            return b;
        }
        return "true".equalsIgnoreCase(String.valueOf(o).trim());
    }

    private static Object parseJsonOrRaw(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readValue(s, Object.class);
        } catch (Exception e) {
            return s;
        }
    }

    private static Object parseIfString(Object value) {
        return value instanceof String s ? parseJsonOrRaw(s) : value;
    }

    private static Object stripParams(Object params) {
        if (!(params instanceof Map<?, ?> m)) {
            return params;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String key = String.valueOf(e.getKey());
            if (!VOLATILE_CHART_PARAM_KEYS.contains(key) && !isEffectivelyEmpty(e.getValue())) {
                copy.put(key, e.getValue());
            }
        }
        return copy;
    }

    private static String idKey(Object o) {
        if (o == null) {
            return "";
        }
        if (o instanceof Number) {
            return canonical(o);
        }
        return String.valueOf(o).trim();
    }

    /** Build a map numeric chartId -> chart uuid from a dashboard position object. */
    private static Map<String, String> positionIdToUuid(Object position) {
        Map<String, String> map = new LinkedHashMap<>();
        if (!(position instanceof Map<?, ?> pm)) {
            return map;
        }
        for (Object v : pm.values()) {
            if (v instanceof Map<?, ?> node && "CHART".equals(node.get("type"))) {
                Map<?, ?> meta = node.get("meta") instanceof Map<?, ?> mm ? mm : Map.of();
                Object id = meta.get("chartId");
                Object uuid = meta.get("uuid");
                if (id != null && uuid != null) {
                    map.put(idKey(id), String.valueOf(uuid));
                }
            }
        }
        return map;
    }

    private static Object remapIdList(Object list, Map<String, String> idToUuid) {
        if (!(list instanceof List<?> l)) {
            return list;
        }
        List<Object> out = new ArrayList<>();
        for (Object o : l) {
            String uuid = idToUuid.get(idKey(o));
            if (uuid != null) {
                out.add(uuid);
            }
        }
        return out;
    }

    private static Object remapIdKeyedMap(Object mapObj, Map<String, String> idToUuid,
                                          boolean configValues) {
        if (!(mapObj instanceof Map<?, ?> m)) {
            return mapObj;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String uuid = idToUuid.get(idKey(e.getKey()));
            if (uuid == null) {
                continue; // stale reference (e.g. chart removed from the dashboard)
            }
            Object value = e.getValue();
            if (configValues && value instanceof Map<?, ?> cfg) {
                value = remapChartConfig(cfg, uuid, idToUuid);
            }
            out.put(uuid, value);
        }
        return out;
    }

    private static Object remapChartConfig(Map<?, ?> cfg, String uuid, Map<String, String> idToUuid) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : cfg.entrySet()) {
            String k = String.valueOf(e.getKey());
            Object v = e.getValue();
            if ("id".equals(k)) {
                copy.put(k, uuid);
            } else if ("crossFilters".equals(k) && v instanceof Map<?, ?> cf) {
                copy.put(k, remapScopeContainer(cf, idToUuid));
            } else {
                copy.put(k, v);
            }
        }
        return copy;
    }

    private static Object remapScopeContainer(Map<?, ?> cf, Map<String, String> idToUuid) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : cf.entrySet()) {
            String k = String.valueOf(e.getKey());
            Object v = e.getValue();
            if ("chartsInScope".equals(k)) {
                copy.put(k, remapIdList(v, idToUuid));
            } else if ("scope".equals(k) && v instanceof Map<?, ?> scope) {
                Map<String, Object> sc = new LinkedHashMap<>();
                for (Map.Entry<?, ?> se : scope.entrySet()) {
                    String sk = String.valueOf(se.getKey());
                    if ("excluded".equals(sk)) {
                        sc.put(sk, remapIdList(se.getValue(), idToUuid));
                    } else {
                        sc.put(sk, se.getValue());
                    }
                }
                copy.put(k, sc);
            } else {
                copy.put(k, v);
            }
        }
        return copy;
    }

    private static Object normalizeDashboardMetadata(Object metadata, Map<String, String> idToUuid,
                                                    Map<String, String> datasetIdToUuid) {
        if (!(metadata instanceof Map<?, ?> m)) {
            return metadata;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String key = String.valueOf(e.getKey());
            Object value = e.getValue();
            if (isEffectivelyEmpty(value)) {
                continue;
            }
            switch (key) {
                case "chart_configuration" -> copy.put(key, remapIdKeyedMap(value, idToUuid, true));
                case "global_chart_configuration" -> {
                    if (value instanceof Map<?, ?> gc) {
                        Map<String, Object> g = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> ge : gc.entrySet()) {
                            String gk = String.valueOf(ge.getKey());
                            if ("chartsInScope".equals(gk)) {
                                g.put(gk, remapIdList(ge.getValue(), idToUuid));
                            } else if ("scope".equals(gk) && ge.getValue() instanceof Map<?, ?> sc) {
                                Map<String, Object> scopy = new LinkedHashMap<>();
                                for (Map.Entry<?, ?> se : sc.entrySet()) {
                                    String sk = String.valueOf(se.getKey());
                                    if ("excluded".equals(sk)) {
                                        scopy.put(sk, remapIdList(se.getValue(), idToUuid));
                                    } else {
                                        scopy.put(sk, se.getValue());
                                    }
                                }
                                g.put(gk, scopy);
                            } else {
                                g.put(gk, ge.getValue());
                            }
                        }
                        copy.put(key, g);
                    }
                }
                case "expanded_slices" -> copy.put(key, remapIdKeyedMap(value, idToUuid, false));
                case "timed_refresh_immune_slices" -> copy.put(key, remapIdList(value, idToUuid));
                case "native_filter_configuration" ->
                        copy.put(key, normalizeNativeFilters(value, idToUuid, datasetIdToUuid));
                case "filter_scopes" -> copy.put(key, normalizeFilterScopes(value, idToUuid));
                case "default_filters" -> copy.put(key, normalizeDefaultFilters(value, idToUuid));
                default -> copy.put(key, value);
            }
        }
        return copy;
    }

    private static Object normalizeNativeFilters(Object value, Map<String, String> idToUuid,
                                                 Map<String, String> datasetIdToUuid) {
        if (!(value instanceof List<?> filters)) {
            return value;
        }
        List<Object> out = new ArrayList<>();
        for (Object f : filters) {
            if (!(f instanceof Map<?, ?> filterMap)) {
                out.add(f);
                continue;
            }
            Map<String, Object> filter = new LinkedHashMap<>();
            for (Map.Entry<?, ?> fe : filterMap.entrySet()) {
                String fk = String.valueOf(fe.getKey());
                Object fv = fe.getValue();
                if ("targets".equals(fk) && fv instanceof List<?> targets) {
                    List<Object> normTargets = new ArrayList<>();
                    for (Object t : targets) {
                        if (t instanceof Map<?, ?> targetMap) {
                            Map<String, Object> target = new LinkedHashMap<>();
                            for (Map.Entry<?, ?> te : targetMap.entrySet()) {
                                String tk = String.valueOf(te.getKey());
                                if ("datasetId".equals(tk) || "datasetUuid".equals(tk)) {
                                    continue;
                                }
                                target.put(tk, te.getValue());
                            }
                            Object rawUuid = targetMap.get("datasetUuid");
                            Object rawId = targetMap.get("datasetId");
                            String datasetRef = rawUuid != null ? String.valueOf(rawUuid)
                                    : (rawId != null ? datasetIdToUuid.get(idKey(rawId)) : null);
                            if (datasetRef != null) {
                                target.put("datasetUuid", datasetRef);
                            } else {
                                target.put("datasetKey", canonical(rawUuid != null ? rawUuid : rawId));
                            }
                            normTargets.add(target);
                        } else {
                            normTargets.add(t);
                        }
                    }
                    filter.put(fk, normTargets);
                } else if ("scope".equals(fk) && fv instanceof Map<?, ?> scope) {
                    Map<String, Object> sc = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> se : scope.entrySet()) {
                        String sk = String.valueOf(se.getKey());
                        if ("excluded".equals(sk)) {
                            sc.put(sk, remapIdList(se.getValue(), idToUuid));
                        } else {
                            sc.put(sk, se.getValue());
                        }
                    }
                    filter.put(fk, sc);
                } else {
                    filter.put(fk, fv);
                }
            }
            out.add(filter);
        }
        return out;
    }

    private static Object normalizeFilterScopes(Object value, Map<String, String> idToUuid) {
        if (!(value instanceof Map<?, ?> scopes)) {
            return value;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : scopes.entrySet()) {
            String uuid = idToUuid.get(idKey(e.getKey()));
            if (uuid == null) {
                continue; // stale reference to a chart not present in position
            }
            Object cols = e.getValue();
            if (cols instanceof Map<?, ?> colsMap) {
                Map<String, Object> normCols = new LinkedHashMap<>();
                for (Map.Entry<?, ?> ce : colsMap.entrySet()) {
                    Object attrs = ce.getValue();
                    if (attrs instanceof Map<?, ?> attrsMap) {
                        Map<String, Object> normAttrs = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> ae : attrsMap.entrySet()) {
                            String ak = String.valueOf(ae.getKey());
                            if ("immune".equals(ak)) {
                                normAttrs.put(ak, remapIdList(ae.getValue(), idToUuid));
                            } else {
                                normAttrs.put(ak, ae.getValue());
                            }
                        }
                        normCols.put(String.valueOf(ce.getKey()), normAttrs);
                    } else {
                        normCols.put(String.valueOf(ce.getKey()), attrs);
                    }
                }
                out.put(uuid, normCols);
            } else {
                out.put(uuid, cols);
            }
        }
        return out;
    }

    private static Object normalizeDefaultFilters(Object value, Map<String, String> idToUuid) {
        Object parsed = value instanceof String s ? parseJsonOrRaw(s) : value;
        if (parsed instanceof Map<?, ?> map) {
            return remapIdKeyedMap(map, idToUuid, false);
        }
        return parsed;
    }

    /**
     * Empty/default-like values are ignored in comparisons: Superset adds or
     * drops defaults on import/export (e.g. annotation_layers: [], default_filters: "{}").
     */
    private static boolean isEffectivelyEmpty(Object v) {
        if (v == null) {
            return true;
        }
        if (v instanceof CharSequence cs) {
            String s = cs.toString().trim();
            return s.isEmpty() || s.equals("{}") || s.equals("[]");
        }
        if (v instanceof Map<?, ?> m) {
            return m.isEmpty();
        }
        if (v instanceof java.util.Collection<?> c) {
            return c.isEmpty();
        }
        return false;
    }

    private static Object normalizeQueryContext(Object value) {
        Object parsed = value instanceof String s ? parseJsonOrRaw(s) : value;
        return parsed == null ? null : stripDatasourceIds(parsed);
    }

    private static Object stripDatasourceIds(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                Object v = e.getValue();
                if ("datasource".equals(k)) {
                    if (v instanceof Map<?, ?> ds) {
                        Map<String, Object> dsCopy = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> de : ds.entrySet()) {
                            String dk = String.valueOf(de.getKey());
                            if (!"id".equals(dk)) {
                                dsCopy.put(dk, stripDatasourceIds(de.getValue()));
                            }
                        }
                        copy.put(k, dsCopy);
                    } else if (v instanceof CharSequence cs) {
                        copy.put(k, normalizeDatasourceRef(cs.toString()));
                    } else {
                        copy.put(k, stripDatasourceIds(v));
                    }
                } else if ("slice_id".equals(k)
                        && (v instanceof Number || v instanceof CharSequence)) {
                    // numeric chart id is reassigned by Superset on import
                    continue;
                } else {
                    copy.put(k, stripDatasourceIds(v));
                }
            }
            return copy;
        }
        if (o instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object item : l) {
                out.add(stripDatasourceIds(item));
            }
            return out;
        }
        return o;
    }

    /** Normalize "<numeric-id>__<type>" datasource references to "__<type>". */
    private static String normalizeDatasourceRef(String ref) {
        int i = ref.indexOf("__");
        if (i > 0 && ref.substring(0, i).chars().allMatch(Character::isDigit)) {
            return ref.substring(i);
        }
        return ref;
    }

    @SuppressWarnings("unchecked")
    static String normalizePosition(Object position) {
        if (!(position instanceof Map<?, ?> pm)) {
            return canonical(position);
        }
        Set<String> visited = new HashSet<>();
        List<Object> roots = new ArrayList<>();
        if (pm.get("ROOT_ID") instanceof Map<?, ?>) {
            roots.add(normalizePositionNode("ROOT_ID", pm, visited));
        }
        for (Map.Entry<?, ?> e : pm.entrySet()) {
            String id = String.valueOf(e.getKey());
            if (visited.contains(id) || !(e.getValue() instanceof Map<?, ?>)) {
                continue;
            }
            roots.add(normalizePositionNode(id, pm, visited));
        }
        return canonical(roots);
    }

    private static Object normalizePositionNode(String id, Map<?, ?> pm, Set<String> visited) {
        if (!(pm.get(id) instanceof Map<?, ?> node)) {
            return Map.of("missing", true);
        }
        if (!visited.add(id)) {
            return Map.of("cycle", true);
        }
        String type = String.valueOf(node.get("type"));
        Map<?, ?> meta = node.get("meta") instanceof Map<?, ?> mm ? mm : Map.of();
        if ("CHART".equals(type)) {
            Map<String, Object> chart = new LinkedHashMap<>();
            chart.put("type", "CHART");
            chart.put("uuid", meta.get("uuid"));
            chart.put("width", meta.get("width"));
            chart.put("height", meta.get("height"));
            return chart;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", type);
        out.put("meta", meta);
        if (node.get("children") instanceof List<?> children) {
            List<Object> normChildren = new ArrayList<>();
            for (Object child : children) {
                String childId = String.valueOf(child);
                if (pm.get(childId) instanceof Map<?, ?>) {
                    normChildren.add(normalizePositionNode(childId, pm, visited));
                }
            }
            out.put("children", normChildren);
        }
        return out;
    }

    /** Deterministic JSON-like canonical representation (sorted keys). */
    static String canonical(Object o) {
        if (o == null) {
            return "null";
        }
        if (o instanceof Map<?, ?> m) {
            TreeMap<String, String> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                sorted.put(String.valueOf(e.getKey()), canonical(e.getValue()));
            }
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, String> e : sorted.entrySet()) {
                if (!first) {
                    sb.append(",");
                }
                first = false;
                sb.append(quote(e.getKey())).append(":").append(e.getValue());
            }
            return sb.append("}").toString();
        }
        if (o instanceof List<?> l) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) {
                    sb.append(",");
                }
                sb.append(canonical(l.get(i)));
            }
            return sb.append("]").toString();
        }
        if (o instanceof Boolean b) {
            return b.toString();
        }
        if (o instanceof Number n) {
            try {
                return new BigDecimal(n.toString()).stripTrailingZeros().toPlainString();
            } catch (Exception e) {
                return n.toString();
            }
        }
        return quote(String.valueOf(o));
    }

    private static String quote(String s) {
        try {
            return MAPPER.writeValueAsString(s);
        } catch (Exception e) {
            return "\"" + s.replace("\"", "\\\"") + "\"";
        }
    }
}
