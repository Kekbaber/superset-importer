package com.company.supersetimporter.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** JSON request body for {@code POST /api/import}. */
public class ImportRequest {
    public String baseUrl;
    public String username;
    public String password;
    public String profile;
    /** Job log language: ru (default) | en. */
    public String lang;
    public List<ArchiveSpec> archives = new ArrayList<>();

    public static class ArchiveSpec {
        public String uploadId;
        /** assets | dashboard | chart | dataset | database */
        public String endpoint = "assets";
        public boolean removeDb = true;
        /** Re-attach datasets that exist on the target in another DB to the target's DB. */
        public boolean remapDb = true;
        public boolean syncColumns;
        public boolean syncMetrics;
        /**
         * Explicit user-chosen database remap for assets import, keyed by the archive's
         * source database UUID. Datasets referencing that source DB are re-attached to
         * the chosen existing database on the target server (sparse import; the source
         * database definition is not imported).
         */
        public Map<String, DatabaseOverride> dbOverrides = new LinkedHashMap<>();
        public Selection selection = new Selection();
    }

    /** Target database/catalog/schema for datasets from one archive database. */
    public static class DatabaseOverride {
        public String databaseUuid;
        /** Optional catalog override; blank/null keeps the archive/default value. */
        public String catalog;
        /** Optional schema override; blank/null keeps the archive/default value. */
        public String schema;
    }

    public static class Selection {
        public List<String> dashboards = new ArrayList<>();
        public List<String> charts = new ArrayList<>();
        public List<String> datasets = new ArrayList<>();
        public List<String> databases = new ArrayList<>();
    }
}
