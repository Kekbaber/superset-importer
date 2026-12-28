package com.company.supersetimporter.model;

import java.util.List;

/** Summary of an uploaded Superset dashboard export archive (for the preview UI). */
public record ArchivePreview(
        String uploadId,
        String fileName,
        long size,
        String metadataVersion,
        String metadataType,
        List<DashboardInfo> dashboards,
        List<ChartInfo> charts,
        List<DatasetInfo> datasets,
        List<DatabaseInfo> databases) {

    public record DashboardInfo(String uuid, String title, String slug, int chartCount, List<String> chartUuids) {
    }

    public record ChartInfo(String uuid, String name, String vizType, String datasetUuid) {
    }

    public record DatasetInfo(String uuid, String tableName, String schema, String catalog, String databaseUuid) {
    }

    public record DatabaseInfo(String uuid, String name) {
    }
}
