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
