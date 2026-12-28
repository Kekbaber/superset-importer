package com.company.supersetimporter.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.List;

public class Job {

    private String id;
    private String status; // QUEUED, RUNNING, DONE, ERROR, INTERRUPTED
    private String baseUrl;
    private String username;
    private String password;
    private boolean changeType;
    private boolean removeDb;
    private String archiveDir;
    private String fileName;
    private String targetName;
    private String endpoint;
    private boolean syncColumns;
    private boolean syncMetrics;
    private String selectionJson;
    private String error;
    private String createdAt;
    private String startedAt;
    private String finishedAt;
    private final List<String> log = new ArrayList<>();

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    @JsonIgnore
    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public boolean isChangeType() {
        return changeType;
    }

    public void setChangeType(boolean changeType) {
        this.changeType = changeType;
    }

    public boolean isRemoveDb() {
        return removeDb;
    }

    public void setRemoveDb(boolean removeDb) {
        this.removeDb = removeDb;
    }

    public String getArchiveDir() {
        return archiveDir;
    }

    public void setArchiveDir(String archiveDir) {
        this.archiveDir = archiveDir;
    }

    public String getFileName() {
        return fileName;
    }

    public void setFileName(String fileName) {
        this.fileName = fileName;
    }

    public String getTargetName() {
        return targetName;
    }

    public void setTargetName(String targetName) {
        this.targetName = targetName;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public boolean isSyncColumns() {
        return syncColumns;
    }

    public void setSyncColumns(boolean syncColumns) {
        this.syncColumns = syncColumns;
    }

    public boolean isSyncMetrics() {
        return syncMetrics;
    }

    public void setSyncMetrics(boolean syncMetrics) {
        this.syncMetrics = syncMetrics;
    }

    @JsonIgnore
    public String getSelectionJson() {
        return selectionJson;
    }

    public void setSelectionJson(String selectionJson) {
        this.selectionJson = selectionJson;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public String getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(String startedAt) {
        this.startedAt = startedAt;
    }

    public String getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(String finishedAt) {
        this.finishedAt = finishedAt;
    }

    public List<String> getLog() {
        return log;
    }

    public synchronized void appendLog(String line) {
        log.add(line);
    }
}
