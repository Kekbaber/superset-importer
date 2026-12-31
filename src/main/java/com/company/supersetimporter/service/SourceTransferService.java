package com.company.supersetimporter.service;

import com.company.supersetimporter.model.ArchivePreview;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;

/**
 * Reads dashboards from a source Superset profile and exports them as archives
 * into the regular uploads directory (used by the profile-to-profile transfer tab).
 */
@Service
public class SourceTransferService {

    private final ArchiveService archiveService;
    private final Duration connectTimeout;
    private final Duration requestTimeout;

    public SourceTransferService(ArchiveService archiveService,
                                 @Value("${importer.source-connect-timeout-seconds:15}") int connectTimeoutSeconds,
                                 @Value("${importer.source-timeout-seconds:180}") int requestTimeoutSeconds) {
        this.archiveService = archiveService;
        this.connectTimeout = Duration.ofSeconds(Math.max(1, connectTimeoutSeconds));
        this.requestTimeout = Duration.ofSeconds(Math.max(1, requestTimeoutSeconds));
    }

    public Map<String, Object> listDashboards(String baseUrl, String username, String password,
                                              String search, int page, int pageSize) {
        try {
            SupersetClient client = new SupersetClient(connectTimeout, requestTimeout);
            String token = client.login(baseUrl, username, password);
            return client.listDashboards(baseUrl, token, search, page, pageSize);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("source dashboard list failed: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    public ArchivePreview exportDashboard(String baseUrl, String username, String password, long dashboardId) {
        try {
            SupersetClient client = new SupersetClient(connectTimeout, requestTimeout);
            String token = client.login(baseUrl, username, password);
            byte[] zip = client.exportDashboardZip(baseUrl, token, dashboardId);
            return archiveService.storeExported(zip, "dashboard_export_" + dashboardId + ".zip");
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("source export failed: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }
}
