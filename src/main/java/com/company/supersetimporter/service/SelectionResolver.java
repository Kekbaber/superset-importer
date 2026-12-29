package com.company.supersetimporter.service;

import com.company.supersetimporter.model.ArchivePreview;
import com.company.supersetimporter.model.ImportRequest;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Single source of truth for the dependency closure
 * dashboard -> charts -> datasets -> databases. Used by both archive filtering
 * and server-side comparison; the frontend keeps a mirror in index.html
 * (addDependencies/pruneUp) and must stay in sync.
 */
public final class SelectionResolver {

    private SelectionResolver() {
    }

    public record Sets(Set<String> dashboards, Set<String> charts,
                       Set<String> datasets, Set<String> databases) {
    }

    public static Sets resolve(ArchivePreview p, String endpoint, boolean removeDb,
                               ImportRequest.Selection selection) {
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

        Set<String> chartUuids = new HashSet<>();
        p.charts().forEach(c -> chartUuids.add(c.uuid()));
        Set<String> datasetUuids = new HashSet<>();
        p.datasets().forEach(d -> datasetUuids.add(d.uuid()));
        Set<String> dbUuids = new HashSet<>();
        p.databases().forEach(d -> dbUuids.add(d.uuid()));
        Map<String, String> chartDataset = new LinkedHashMap<>();
        p.charts().forEach(c -> chartDataset.put(c.uuid(), c.datasetUuid()));
        Map<String, String> datasetDb = new LinkedHashMap<>();
        p.datasets().forEach(d -> datasetDb.put(d.uuid(), d.databaseUuid()));

        boolean changed = !"dashboard_only".equals(ep);
        while (changed) {
            changed = false;
            for (ArchivePreview.DashboardInfo d : p.dashboards()) {
                if (selDash.contains(d.uuid())) {
                    for (String cu : d.chartUuids()) {
                        if (chartUuids.contains(cu) && selChart.add(cu)) {
                            changed = true;
                        }
                    }
                }
            }
            for (String cu : new java.util.ArrayList<>(selChart)) {
                String ds = chartDataset.get(cu);
                if (ds != null && datasetUuids.contains(ds) && selDataset.add(ds)) {
                    changed = true;
                }
            }
            if (!skipDb) {
                for (String dsu : new java.util.ArrayList<>(selDataset)) {
                    String db = datasetDb.get(dsu);
                    if (db != null && dbUuids.contains(db) && selDb.add(db)) {
                        changed = true;
                    }
                }
            }
        }
        return new Sets(selDash, selChart, selDataset, selDb);
    }
}
