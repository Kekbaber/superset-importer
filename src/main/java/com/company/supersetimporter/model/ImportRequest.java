package com.company.supersetimporter.model;

import java.util.ArrayList;
import java.util.List;

/** JSON request body for {@code POST /api/import}. */
public class ImportRequest {
    public String baseUrl;
    public String username;
    public String password;
    public String profile;
    public List<ArchiveSpec> archives = new ArrayList<>();

    public static class ArchiveSpec {
        public String uploadId;
        /** assets | dashboard | chart | dataset | database */
        public String endpoint = "assets";
        public boolean removeDb = true;
        public boolean syncColumns;
        public boolean syncMetrics;
        public Selection selection = new Selection();
    }

    public static class Selection {
        public List<String> dashboards = new ArrayList<>();
        public List<String> charts = new ArrayList<>();
        public List<String> datasets = new ArrayList<>();
        public List<String> databases = new ArrayList<>();
    }
}
