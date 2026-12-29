package com.company.supersetimporter.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompareServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Map<String, Object> dashboardArchive() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("b", 2);
        meta.put("a", 1);
        Map<String, Object> position = new LinkedHashMap<>();
        Map<String, Object> chart = new LinkedHashMap<>();
        chart.put("type", "CHART");
        chart.put("parents", List.of("ROOT_ID", "GRID_ID"));
        chart.put("meta", Map.of("width", 6, "height", 85, "chartId", 999, "uuid", "c1"));
        position.put("CHART-1", chart);

        Map<String, Object> d = new LinkedHashMap<>();
        d.put("dashboard_title", "Dash");
        d.put("slug", null);
        d.put("published", false);
        d.put("css", "");
        d.put("metadata", meta);
        d.put("position", position);
        return d;
    }

    private static JsonNode dashboardServer(String title, int width) throws Exception {
        String pos = "{\"CHART-1\":{\"type\":\"CHART\",\"parents\":[\"ROOT_ID\",\"GRID_ID\"],"
                + "\"meta\":{\"width\":" + width + ",\"height\":85,\"chartId\":1,\"uuid\":\"c1\"}}}";
        String json = "{\"dashboard_title\":\"" + title + "\",\"slug\":null,\"published\":false,\"css\":\"\","
                + "\"json_metadata\":\"{\\\"a\\\":1,\\\"b\\\":2}\","
                + "\"position_json\":" + MAPPER.writeValueAsString(pos) + "}";
        return MAPPER.readTree(json);
    }

    @Test
    void dashboardSameWhenOnlyVolatileIdsDiffer() throws Exception {
        assertFalse(CompareService.dashboardChanged(dashboardArchive(), dashboardServer("Dash", 6)));
    }

    @Test
    void dashboardChangedOnTitle() throws Exception {
        assertTrue(CompareService.dashboardChanged(dashboardArchive(), dashboardServer("Other", 6)));
    }

    @Test
    void dashboardChangedOnChartSize() throws Exception {
        assertTrue(CompareService.dashboardChanged(dashboardArchive(), dashboardServer("Dash", 12)));
    }

    @Test
    void reportsChangedFieldNames() throws Exception {
        assertEquals(List.of("dashboard_title"),
                CompareService.dashboardChangedFields(dashboardArchive(), dashboardServer("Other", 6)));
        assertEquals(List.of("position"),
                CompareService.dashboardChangedFields(dashboardArchive(), dashboardServer("Dash", 12)));
    }

    @Test
    void chartIgnoresVolatileParams() throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("slice_name", "C");
        archive.put("viz_type", "table");
        archive.put("description", null);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("slice_id", 10);
        params.put("datasource", "10__table");
        params.put("dashboards", List.of(5));
        params.put("row_limit", 1000);
        archive.put("params", params);

        JsonNode server = MAPPER.readTree("{\"slice_name\":\"C\",\"viz_type\":\"table\",\"description\":null,"
                + "\"params\":\"{\\\"slice_id\\\":99,\\\"datasource\\\":\\\"99__table\\\","
                + "\\\"dashboards\\\":[7],\\\"row_limit\\\":1000}\"}");

        assertFalse(CompareService.chartChanged(archive, server));

        JsonNode serverChanged = MAPPER.readTree("{\"slice_name\":\"C\",\"viz_type\":\"table\",\"description\":null,"
                + "\"params\":\"{\\\"row_limit\\\":500}\"}");
        assertTrue(CompareService.chartChanged(archive, serverChanged));
    }

    @Test
    void dashboardMetadataIgnoresStaleChartConfigAndNumericIds() throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("dashboard_title", "D");
        archive.put("slug", null);
        archive.put("published", false);
        archive.put("css", "");
        Map<String, Object> pos = new LinkedHashMap<>();
        Map<String, Object> chart = new LinkedHashMap<>();
        chart.put("type", "CHART");
        chart.put("parents", List.of("ROOT_ID"));
        chart.put("meta", Map.of("width", 6, "height", 85, "chartId", 582, "uuid", "u-582"));
        pos.put("CHART-1", chart);
        archive.put("position", pos);
        Map<String, Object> cc = new LinkedHashMap<>();
        cc.put("582", Map.of("id", 582, "crossFilters", Map.of("scope", "global", "chartsInScope", List.of(582))));
        cc.put("583", Map.of("id", 583, "crossFilters", Map.of("scope", "global")));
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("chart_configuration", cc);
        archive.put("metadata", meta);

        String posServer = "{\"CHART-1\":{\"type\":\"CHART\",\"parents\":[\"ROOT_ID\"],"
                + "\"meta\":{\"width\":6,\"height\":85,\"chartId\":99,\"uuid\":\"u-582\"}}}";
        String metaServer = "{\"chart_configuration\":{\"99\":{\"id\":99,"
                + "\"crossFilters\":{\"scope\":\"global\",\"chartsInScope\":[99]}}}}";
        JsonNode server = MAPPER.readTree("{\"dashboard_title\":\"D\",\"slug\":null,\"published\":false,"
                + "\"css\":\"\",\"json_metadata\":" + MAPPER.writeValueAsString(metaServer)
                + ",\"position_json\":" + MAPPER.writeValueAsString(posServer) + "}");
        assertFalse(CompareService.dashboardChanged(archive, server));
    }

    @Test
    void nativeFilterDatasetIdResolvedToUuidAndScopeExcludedRemapped() throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("dashboard_title", "D");
        archive.put("slug", null);
        archive.put("published", false);
        archive.put("css", "");
        Map<String, Object> archiveChart = new LinkedHashMap<>();
        archiveChart.put("type", "CHART");
        archiveChart.put("parents", List.of("ROOT_ID"));
        archiveChart.put("meta", Map.of("width", 6, "height", 85, "chartId", 582, "uuid", "u-582"));
        archive.put("position", Map.of("CHART-old", archiveChart));

        Map<String, Object> targetA = new LinkedHashMap<>();
        targetA.put("datasetUuid", "ds-uuid");
        targetA.put("column", Map.of("name", "col1"));
        Map<String, Object> filterA = new LinkedHashMap<>();
        filterA.put("id", "F1");
        filterA.put("targets", List.of(targetA));
        filterA.put("scope", Map.of("excluded", List.of(582)));
        Map<String, Object> metaA = new LinkedHashMap<>();
        metaA.put("native_filter_configuration", List.of(filterA));
        archive.put("metadata", metaA);

        String metaServerStr = "{\"native_filter_configuration\":[{\"id\":\"F1\","
                + "\"targets\":[{\"datasetId\":34,\"column\":{\"name\":\"col1\"}}],"
                + "\"scope\":{\"excluded\":[99]}}]}";
        String posServer = "{\"CHART-new\":{\"type\":\"CHART\",\"parents\":[\"ROOT_ID\"],"
                + "\"meta\":{\"width\":6,\"height\":85,\"chartId\":99,\"uuid\":\"u-582\"}}}";
        JsonNode server = MAPPER.readTree("{\"dashboard_title\":\"D\",\"slug\":null,\"published\":false,"
                + "\"css\":\"\",\"json_metadata\":" + MAPPER.writeValueAsString(metaServerStr)
                + ",\"position_json\":" + MAPPER.writeValueAsString(posServer) + "}");

        assertTrue(CompareService.dashboardChangedFields(archive, server, Map.of()).contains("metadata"));
        assertFalse(CompareService.dashboardChangedFields(archive, server, Map.of("34", "ds-uuid")).contains("metadata"));
        assertFalse(CompareService.dashboardChangedFields(archive, server, Map.of("34", "ds-uuid")).contains("position"));
    }

    @Test
    void dashboardStaleChartIdsInCrossFiltersResolvedAcrossEnvironments() throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("dashboard_title", "D");
        archive.put("slug", null);
        archive.put("published", false);
        archive.put("css", "");
        Map<String, Object> posA = new LinkedHashMap<>();
        posA.put("CHART-old1", Map.of("type", "CHART", "parents", List.of("ROOT_ID"),
                "meta", Map.of("width", 6, "height", 10, "chartId", 100, "uuid", "uuid-a")));
        posA.put("CHART-old2", Map.of("type", "CHART", "parents", List.of("ROOT_ID"),
                "meta", Map.of("width", 6, "height", 10, "chartId", 200, "uuid", "uuid-b")));
        archive.put("position", posA);
        Map<String, Object> cfgA = new LinkedHashMap<>();
        cfgA.put("id", 100);
        cfgA.put("crossFilters", Map.of("scope", "global", "chartsInScope", List.of(100, 200)));
        Map<String, Object> metaA = new LinkedHashMap<>();
        metaA.put("chart_configuration", Map.of("100", cfgA));
        archive.put("metadata", metaA);

        // Target env: position has new numeric ids, but crossFilters still hold stale archive ids.
        Map<String, Object> posB = new LinkedHashMap<>();
        posB.put("CHART-new1", Map.of("type", "CHART", "parents", List.of("ROOT_ID"),
                "meta", Map.of("width", 6, "height", 10, "chartId", 5, "uuid", "uuid-a")));
        posB.put("CHART-new2", Map.of("type", "CHART", "parents", List.of("ROOT_ID"),
                "meta", Map.of("width", 6, "height", 10, "chartId", 6, "uuid", "uuid-b")));
        Map<String, Object> cfgB = new LinkedHashMap<>();
        cfgB.put("id", 5);
        cfgB.put("crossFilters", Map.of("scope", "global", "chartsInScope", List.of(100, 200)));
        Map<String, Object> metaB = new LinkedHashMap<>();
        metaB.put("chart_configuration", Map.of("5", cfgB));

        String json = "{\"dashboard_title\":\"D\",\"slug\":null,\"published\":false,\"css\":\"\","
                + "\"json_metadata\":" + MAPPER.writeValueAsString(MAPPER.writeValueAsString(metaB))
                + ",\"position_json\":" + MAPPER.writeValueAsString(MAPPER.writeValueAsString(posB)) + "}";
        JsonNode server = MAPPER.readTree(json);
        assertFalse(CompareService.dashboardChangedFields(archive, server).contains("metadata"));

        // A genuinely different cross-filter scope must still be reported.
        cfgB.put("crossFilters", Map.of("scope", "global", "chartsInScope", List.of(100)));
        String changedJson = "{\"dashboard_title\":\"D\",\"slug\":null,\"published\":false,\"css\":\"\","
                + "\"json_metadata\":" + MAPPER.writeValueAsString(MAPPER.writeValueAsString(metaB))
                + ",\"position_json\":" + MAPPER.writeValueAsString(MAPPER.writeValueAsString(posB)) + "}";
        assertTrue(CompareService.dashboardChangedFields(archive, MAPPER.readTree(changedJson))
                .contains("metadata"));
    }

    @Test
    void filterScopesAndDefaultFiltersNormalized() throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("dashboard_title", "D");
        archive.put("slug", null);
        archive.put("published", false);
        archive.put("css", "");
        Map<String, Object> archiveChart = new LinkedHashMap<>();
        archiveChart.put("type", "CHART");
        archiveChart.put("parents", List.of("ROOT_ID"));
        archiveChart.put("meta", Map.of("width", 6, "height", 85, "chartId", 582, "uuid", "u-582"));
        archive.put("position", Map.of("CHART-1", archiveChart));
        Map<String, Object> metaA = new LinkedHashMap<>();
        metaA.put("filter_scopes", Map.of("582", Map.of("col1", Map.of("immune", List.of(582)))));
        metaA.put("default_filters", "{\"582\":[\"v\"]}");
        archive.put("metadata", metaA);

        String metaServerStr = "{\"filter_scopes\":{\"99\":{\"col1\":{\"immune\":[99]}}},"
                + "\"default_filters\":\"{\\\"99\\\":[\\\"v\\\"]}\"}";
        String posServer = "{\"CHART-1\":{\"type\":\"CHART\",\"parents\":[\"ROOT_ID\"],"
                + "\"meta\":{\"width\":6,\"height\":85,\"chartId\":99,\"uuid\":\"u-582\"}}}";
        JsonNode server = MAPPER.readTree("{\"dashboard_title\":\"D\",\"slug\":null,\"published\":false,"
                + "\"css\":\"\",\"json_metadata\":" + MAPPER.writeValueAsString(metaServerStr)
                + ",\"position_json\":" + MAPPER.writeValueAsString(posServer) + "}");
        assertFalse(CompareService.dashboardChanged(archive, server));
    }

    @Test
    void chartQueryContextIgnoresDatasourceId() throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("slice_name", "C");
        archive.put("viz_type", "table");
        archive.put("description", null);
        archive.put("params", Map.of("row_limit", 100));
        archive.put("query_context",
                "{\"datasource\":{\"id\":34,\"type\":\"table\"},\"force\":false}");

        JsonNode server = MAPPER.readTree("{\"slice_name\":\"C\",\"viz_type\":\"table\","
                + "\"description\":null,\"params\":\"{\\\"row_limit\\\":100}\","
                + "\"query_context\":\"{\\\"datasource\\\":{\\\"id\\\":99,\\\"type\\\":\\\"table\\\"},"
                + "\\\"force\\\":false}\"}");
        assertFalse(CompareService.chartChanged(archive, server));

        JsonNode changed = MAPPER.readTree("{\"slice_name\":\"C\",\"viz_type\":\"table\","
                + "\"description\":null,\"params\":\"{\\\"row_limit\\\":100}\","
                + "\"query_context\":\"{\\\"datasource\\\":{\\\"id\\\":99,\\\"type\\\":\\\"table\\\"},"
                + "\\\"force\\\":true}\"}");
        assertTrue(CompareService.chartChanged(archive, changed));
    }

    @Test
    void chartQueryContextIgnoresDatasourceStringAndSliceId() throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("slice_name", "C");
        archive.put("viz_type", "table");
        archive.put("description", null);
        archive.put("params", Map.of("row_limit", 100));
        archive.put("query_context",
                "{\"datasource\":{\"id\":251,\"type\":\"table\"},"
                        + "\"form_data\":{\"datasource\":\"251__table\",\"slice_id\":1343,"
                        + "\"row_limit\":100},\"force\":false}");

        JsonNode server = MAPPER.readTree("{\"slice_name\":\"C\",\"viz_type\":\"table\","
                + "\"description\":null,\"params\":\"{\\\"row_limit\\\":100,\\\"annotation_layers\\\":[]}\","
                + "\"query_context\":\"{\\\"datasource\\\":{\\\"id\\\":20,\\\"type\\\":\\\"table\\\"},"
                + "\\\"form_data\\\":{\\\"datasource\\\":\\\"20__table\\\",\\\"slice_id\\\":305,"
                + "\\\"row_limit\\\":100},\\\"force\\\":false}\"}");
        assertFalse(CompareService.chartChanged(archive, server));

        JsonNode changed = MAPPER.readTree("{\"slice_name\":\"C\",\"viz_type\":\"table\","
                + "\"description\":null,\"params\":\"{\\\"row_limit\\\":100}\","
                + "\"query_context\":\"{\\\"datasource\\\":{\\\"id\\\":20,\\\"type\\\":\\\"table\\\"},"
                + "\\\"form_data\\\":{\\\"datasource\\\":\\\"20__table\\\",\\\"slice_id\\\":305,"
                + "\\\"row_limit\\\":500},\\\"force\\\":false}\"}");
        assertTrue(CompareService.chartChanged(archive, changed));
    }

    @Test
    void datasetComparesColumnsMetricsAndExtra() throws Exception {
        Map<String, Object> colA = new LinkedHashMap<>();
        colA.put("column_name", "a");
        colA.put("expression", null);
        colA.put("type", "INT");
        colA.put("is_dttm", false);
        colA.put("filterable", true);
        colA.put("groupby", true);
        colA.put("is_active", true);
        colA.put("verbose_name", null);
        colA.put("description", null);
        colA.put("python_date_format", null);
        colA.put("advanced_data_type", null);
        colA.put("extra", null);
        Map<String, Object> colB = new LinkedHashMap<>(colA);
        colB.put("column_name", "b");
        colB.put("type", "TEXT");
        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("metric_name", "count");
        metric.put("metric_type", "count");
        metric.put("expression", "COUNT(*)");
        metric.put("description", null);
        metric.put("d3format", null);
        metric.put("currency", null);
        metric.put("extra", null);
        metric.put("verbose_name", "COUNT(*)");
        metric.put("warning_text", null);

        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("table_name", "t");
        archive.put("schema", null);
        archive.put("catalog", "c");
        archive.put("sql", "select 1");
        archive.put("main_dttm_col", null);
        archive.put("description", null);
        archive.put("filter_select_enabled", true);
        archive.put("columns", List.of(colA, colB));
        archive.put("metrics", List.of(metric));

        Map<String, Object> serverColA = new LinkedHashMap<>(colA);
        serverColA.put("id", 1);
        serverColA.put("uuid", "u1");
        serverColA.put("changed_on", "x");
        serverColA.put("type_generic", "NUMERIC");
        Map<String, Object> serverColB = new LinkedHashMap<>(colB);
        serverColB.put("id", 2);
        serverColB.put("uuid", "u2");
        serverColB.put("changed_on", "x");
        serverColB.put("type_generic", "STRING");
        Map<String, Object> serverMetric = new LinkedHashMap<>(metric);
        serverMetric.put("id", 1);
        serverMetric.put("uuid", "m1");
        serverMetric.put("changed_on", "x");

        Map<String, Object> serverMap = new LinkedHashMap<>();
        serverMap.put("table_name", "t");
        serverMap.put("schema", null);
        serverMap.put("catalog", "c");
        serverMap.put("sql", "select 1");
        serverMap.put("main_dttm_col", null);
        serverMap.put("description", null);
        serverMap.put("filter_select_enabled", true);
        serverMap.put("columns", List.of(serverColB, serverColA));
        serverMap.put("metrics", List.of(serverMetric));
        serverMap.put("extra", null);
        JsonNode server = MAPPER.valueToTree(serverMap);
        assertFalse(CompareService.datasetChanged(archive, server));

        serverMetric.put("expression", "COUNT(1)");
        JsonNode changed = MAPPER.valueToTree(serverMap);
        assertTrue(CompareService.datasetChangedFields(archive, changed).contains("metrics"));
    }

    @Test
    void databaseComparesFlags() throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("database_name", "db");
        archive.put("expose_in_sqllab", true);
        archive.put("allow_ctas", false);
        JsonNode server = MAPPER.readTree("{\"database_name\":\"db\",\"expose_in_sqllab\":true,"
                + "\"allow_ctas\":false,\"allow_cvas\":false,\"allow_dml\":false,"
                + "\"allow_file_upload\":false,\"allow_run_async\":false,\"impersonate_user\":false,"
                + "\"cache_timeout\":null}");
        assertFalse(CompareService.databaseChanged(archive, server));
        JsonNode changed = MAPPER.readTree("{\"database_name\":\"db\",\"expose_in_sqllab\":false,"
                + "\"allow_ctas\":false,\"allow_cvas\":false,\"allow_dml\":false,"
                + "\"allow_file_upload\":false,\"allow_run_async\":false,\"impersonate_user\":false,"
                + "\"cache_timeout\":null}");
        assertTrue(CompareService.databaseChangedFields(archive, changed).contains("expose_in_sqllab"));
    }

    @Test
    void datasetAndDatabaseCompare() throws Exception {
        Map<String, Object> ds = new LinkedHashMap<>();
        ds.put("table_name", "t");
        ds.put("schema", null);
        ds.put("catalog", "cat");
        ds.put("sql", "select 1");
        ds.put("main_dttm_col", null);
        ds.put("description", null);
        JsonNode dsServer = MAPPER.readTree("{\"table_name\":\"t\",\"schema\":null,\"catalog\":\"cat\","
                + "\"sql\":\"select 1\",\"main_dttm_col\":null,\"description\":null}");
        assertFalse(CompareService.datasetChanged(ds, dsServer));
        JsonNode dsChanged = MAPPER.readTree("{\"table_name\":\"t\",\"schema\":null,\"catalog\":\"cat\","
                + "\"sql\":\"select 2\",\"main_dttm_col\":null,\"description\":null}");
        assertTrue(CompareService.datasetChanged(ds, dsChanged));

        Map<String, Object> db = Map.of("database_name", "mydb");
        assertFalse(CompareService.databaseChanged(db, MAPPER.readTree("{\"database_name\":\"mydb\"}")));
        assertTrue(CompareService.databaseChanged(db, MAPPER.readTree("{\"database_name\":\"other\"}")));
    }

    @Test
    void datasetDatabaseMismatchCanBeRemappedToTarget() throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("table_name", "t");
        archive.put("schema", null);
        archive.put("catalog", "old_cat");
        archive.put("sql", "select 1");
        archive.put("main_dttm_col", null);
        archive.put("description", null);
        archive.put("default_endpoint", null);
        archive.put("offset", 0);
        archive.put("cache_timeout", null);
        archive.put("filter_select_enabled", false);
        archive.put("fetch_values_predicate", null);
        archive.put("extra", null);
        archive.put("columns", List.of());
        archive.put("metrics", List.of());
        archive.put("database_uuid", "db-old");
        JsonNode srv = MAPPER.readTree("{\"table_name\":\"t\",\"schema\":\"public\",\"catalog\":\"new_cat\","
                + "\"sql\":\"select 1\",\"main_dttm_col\":null,\"description\":null,"
                + "\"default_endpoint\":null,\"offset\":0,\"cache_timeout\":null,"
                + "\"filter_select_enabled\":false,\"fetch_values_predicate\":null,"
                + "\"extra\":null,\"columns\":[],\"metrics\":[],"
                + "\"database\":{\"uuid\":\"db-new\"}}");

        assertTrue(CompareService.datasetInDifferentDatabase(archive, "db-new"));
        assertFalse(CompareService.datasetInDifferentDatabase(archive, "db-old"));
        assertFalse(CompareService.datasetInDifferentDatabase(archive, null));
        assertTrue(CompareService.datasetChangedFields(archive, srv).contains("schema"));
        assertTrue(CompareService.datasetChangedFields(archive, srv).contains("catalog"));

        Map<String, Object> remapped = CompareService.remapArchiveDataset(archive, srv, "db-new");
        assertEquals("db-new", remapped.get("database_uuid"));
        assertEquals("new_cat", remapped.get("catalog"));
        assertEquals("public", remapped.get("schema"));
        assertFalse(CompareService.datasetChangedFields(remapped, srv).contains("schema"));
        assertFalse(CompareService.datasetChangedFields(remapped, srv).contains("catalog"));
    }

    @Test
    void datasetChangedWhenBoundToDifferentDatabase() throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("table_name", "t");
        archive.put("database_uuid", "db-old");
        JsonNode server = MAPPER.readTree("{\"table_name\":\"t\",\"database\":{\"uuid\":\"db-new\"}}");

        assertTrue(CompareService.datasetChangedFields(archive, server).contains("database"));
        archive.put("database_uuid", "db-new");
        assertFalse(CompareService.datasetChangedFields(archive, server).contains("database"));
    }

    @Test
    void dashboardPositionIgnoresServerIdsButDetectsNonChartChanges() throws Exception {
        Map<String, Object> posA = new LinkedHashMap<>();
        posA.put("ROOT_ID", Map.of("id", "ROOT_ID", "type", "ROOT", "children", List.of("TABS-A")));
        posA.put("TABS-A", Map.of("id", "TABS-A", "type", "TABS", "children", List.of("TAB-A")));
        posA.put("TAB-A", Map.of("id", "TAB-A", "type", "TAB", "children", List.of("ROW-A"),
                "meta", Map.of("text", "Tab One")));
        posA.put("ROW-A", Map.of("id", "ROW-A", "type", "ROW", "children", List.of("CHART-A"),
                "meta", Map.of("background", "BORDER")));
        posA.put("CHART-A", Map.of("id", "CHART-A", "type", "CHART",
                "parents", List.of("ROOT_ID", "TABS-A", "TAB-A", "ROW-A"),
                "meta", Map.of("width", 12, "height", 50, "chartId", 1, "uuid", "c1")));

        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("dashboard_title", "D");
        archive.put("slug", null);
        archive.put("published", false);
        archive.put("css", "");
        archive.put("metadata", Map.of());
        archive.put("position", posA);

        String posServer = "{\"ROOT_ID\":{\"id\":\"ROOT_ID\",\"type\":\"ROOT\",\"children\":[\"TABS-B\"]},"
                + "\"TABS-B\":{\"id\":\"TABS-B\",\"type\":\"TABS\",\"children\":[\"TAB-B\"]},"
                + "\"TAB-B\":{\"id\":\"TAB-B\",\"type\":\"TAB\",\"children\":[\"ROW-B\"],"
                + "\"meta\":{\"text\":\"Tab One\"}},"
                + "\"ROW-B\":{\"id\":\"ROW-B\",\"type\":\"ROW\",\"children\":[\"CHART-B\"],"
                + "\"meta\":{\"background\":\"BORDER\"}},"
                + "\"CHART-B\":{\"id\":\"CHART-B\",\"type\":\"CHART\","
                + "\"parents\":[\"ROOT_ID\",\"TABS-B\",\"TAB-B\",\"ROW-B\"],"
                + "\"meta\":{\"width\":12,\"height\":50,\"chartId\":2,\"uuid\":\"c1\"}}}";
        JsonNode server = MAPPER.readTree("{\"dashboard_title\":\"D\",\"slug\":null,\"published\":false,"
                + "\"css\":\"\",\"json_metadata\":\"{}\",\"position_json\":"
                + MAPPER.writeValueAsString(posServer) + "}");
        assertFalse(CompareService.dashboardChanged(archive, server));

        String posChanged = posServer.replace("\"Tab One\"", "\"Tab Two\"");
        JsonNode changed = MAPPER.readTree("{\"dashboard_title\":\"D\",\"slug\":null,\"published\":false,"
                + "\"css\":\"\",\"json_metadata\":\"{}\",\"position_json\":"
                + MAPPER.writeValueAsString(posChanged) + "}");
        assertTrue(CompareService.dashboardChangedFields(archive, changed).contains("position"));
    }

    @Test
    void chartParamsAsStringAreParsedAndNormalized() throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("slice_name", "C");
        archive.put("viz_type", "table");
        archive.put("description", null);
        archive.put("params", "{\"slice_id\":10,\"datasource\":\"10__table\",\"row_limit\":1000}");

        JsonNode server = MAPPER.readTree("{\"slice_name\":\"C\",\"viz_type\":\"table\",\"description\":null,"
                + "\"params\":\"{\\\"slice_id\\\":99,\\\"datasource\\\":\\\"99__table\\\",\\\"row_limit\\\":1000}\"}");
        assertFalse(CompareService.chartChanged(archive, server));

        JsonNode changed = MAPPER.readTree("{\"slice_name\":\"C\",\"viz_type\":\"table\",\"description\":null,"
                + "\"params\":\"{\\\"slice_id\\\":99,\\\"datasource\\\":\\\"99__table\\\",\\\"row_limit\\\":500}\"}");
        assertTrue(CompareService.chartChanged(archive, changed));
    }

    @Test
    void canonicalIsKeyOrderIndependent() {
        Map<String, Object> m1 = new LinkedHashMap<>();
        m1.put("b", List.of(1, 2));
        m1.put("a", 1.0);
        Map<String, Object> m2 = new LinkedHashMap<>();
        m2.put("a", 1);
        m2.put("b", List.of(1, 2));
        assertEqualsCanonical(m1, m2);
        assertNotEquals(CompareService.canonical(m1), CompareService.canonical(Map.of("a", 2)));
    }

    private static void assertEqualsCanonical(Object a, Object b) {
        org.junit.jupiter.api.Assertions.assertEquals(CompareService.canonical(a), CompareService.canonical(b));
    }
}
