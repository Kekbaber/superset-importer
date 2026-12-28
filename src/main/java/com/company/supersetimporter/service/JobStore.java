package com.company.supersetimporter.service;

import com.company.supersetimporter.model.Job;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Durable job history backed by an embedded file database (H2 — pure Java, no
 * native libraries, so it runs fine on alpine/musl). Stored under {@code ./data/}.
 */
@Service
public class JobStore {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Connection conn;
    private final SecretCrypto crypto;

    public JobStore(@Value("${importer.db-file:./data/importer}") String dbFile, SecretCrypto crypto) {
        this.crypto = crypto;
        Path p = Path.of(dbFile).toAbsolutePath();
        if (p.getParent() != null) {
            try {
                Files.createDirectories(p.getParent());
            } catch (Exception ignored) {
                // directory may already exist
            }
        }
        try {
            this.conn = DriverManager.getConnection("jdbc:h2:file:" + p + ";DB_CLOSE_ON_EXIT=FALSE");
            init();
        } catch (SQLException e) {
            throw new RuntimeException("cannot open job store: " + e.getMessage(), e);
        }
    }

    private void init() throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute("""
                    CREATE TABLE IF NOT EXISTS jobs (
                        id VARCHAR(64) PRIMARY KEY,
                        status VARCHAR(16) NOT NULL,
                        base_url VARCHAR(512),
                        username VARCHAR(128),
                        password VARCHAR(256),
                        change_type INTEGER,
                        remove_db INTEGER,
                        archive_dir VARCHAR(512),
                        file_name VARCHAR(512),
                        target_name VARCHAR(1000),
                        endpoint VARCHAR(32),
                        sync_columns INTEGER DEFAULT 0,
                        sync_metrics INTEGER DEFAULT 0,
                        selection CLOB,
                        error VARCHAR(2000),
                        log CLOB,
                        created_at VARCHAR(32),
                        started_at VARCHAR(32),
                        finished_at VARCHAR(32)
                    )
                    """);
            // Migrations for databases created by older versions.
            for (String ddl : new String[]{
                    "ALTER TABLE jobs ADD COLUMN IF NOT EXISTS file_name VARCHAR(512)",
                    "ALTER TABLE jobs ADD COLUMN IF NOT EXISTS target_name VARCHAR(1000)",
                    "ALTER TABLE jobs ADD COLUMN IF NOT EXISTS endpoint VARCHAR(32)",
                    "ALTER TABLE jobs ADD COLUMN IF NOT EXISTS sync_columns INTEGER DEFAULT 0",
                    "ALTER TABLE jobs ADD COLUMN IF NOT EXISTS sync_metrics INTEGER DEFAULT 0",
                    "ALTER TABLE jobs ADD COLUMN IF NOT EXISTS selection CLOB"
            }) {
                try {
                    s.execute(ddl);
                } catch (SQLException ignored) {
                    // column already exists
                }
            }
            // Jobs left queued/running when the container stopped are interrupted.
            s.execute("UPDATE jobs SET status='INTERRUPTED' WHERE status IN ('QUEUED','RUNNING')");
        }
    }

    public synchronized void insert(Job job) {
        String sql = """
                MERGE INTO jobs
                    (id, status, base_url, username, password, change_type, remove_db, archive_dir,
                     file_name, target_name, endpoint, sync_columns, sync_metrics, selection,
                     error, log, created_at, started_at, finished_at)
                KEY(id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, job);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("cannot save job: " + e.getMessage(), e);
        }
    }

    public synchronized void update(Job job) {
        insert(job);
    }

    private void bind(PreparedStatement ps, Job job) throws SQLException {
        ps.setString(1, job.getId());
        ps.setString(2, job.getStatus());
        ps.setString(3, job.getBaseUrl());
        ps.setString(4, job.getUsername());
        ps.setString(5, crypto.encrypt(job.getPassword()));
        ps.setInt(6, job.isChangeType() ? 1 : 0);
        ps.setInt(7, job.isRemoveDb() ? 1 : 0);
        ps.setString(8, job.getArchiveDir());
        ps.setString(9, job.getFileName());
        ps.setString(10, job.getTargetName());
        ps.setString(11, job.getEndpoint() == null ? "assets" : job.getEndpoint());
        ps.setInt(12, job.isSyncColumns() ? 1 : 0);
        ps.setInt(13, job.isSyncMetrics() ? 1 : 0);
        ps.setString(14, job.getSelectionJson());
        ps.setString(15, job.getError());
        ps.setString(16, String.join("\n", job.getLog()));
        ps.setString(17, job.getCreatedAt());
        ps.setString(18, job.getStartedAt());
        ps.setString(19, job.getFinishedAt());
    }

    public synchronized Job get(String id) {
        String sql = "SELECT * FROM jobs WHERE id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? map(rs) : null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("cannot load job: " + e.getMessage(), e);
        }
    }

    public synchronized List<Job> list(int limit) {
        String sql = "SELECT * FROM jobs ORDER BY created_at DESC LIMIT ?";
        List<Job> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(map(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("cannot list jobs: " + e.getMessage(), e);
        }
        return result;
    }

    private Job map(ResultSet rs) throws SQLException {
        Job job = new Job();
        job.setId(rs.getString("id"));
        job.setStatus(rs.getString("status"));
        job.setBaseUrl(rs.getString("base_url"));
        job.setUsername(rs.getString("username"));
        job.setPassword(rs.getString("password") == null ? null : crypto.decrypt(rs.getString("password")));
        job.setChangeType(rs.getInt("change_type") == 1);
        job.setRemoveDb(rs.getInt("remove_db") == 1);
        job.setArchiveDir(rs.getString("archive_dir"));
        job.setFileName(rs.getString("file_name"));
        job.setTargetName(rs.getString("target_name"));
        String endpoint = rs.getString("endpoint");
        job.setEndpoint(endpoint == null ? "assets" : endpoint);
        job.setSyncColumns(rs.getInt("sync_columns") == 1);
        job.setSyncMetrics(rs.getInt("sync_metrics") == 1);
        job.setSelectionJson(rs.getString("selection"));
        job.setError(rs.getString("error"));
        String log = rs.getString("log");
        if (log != null && !log.isEmpty()) {
            for (String line : log.split("\n", -1)) {
                job.appendLog(line);
            }
        }
        job.setCreatedAt(rs.getString("created_at"));
        job.setStartedAt(rs.getString("started_at"));
        job.setFinishedAt(rs.getString("finished_at"));
        return job;
    }

    public static String now() {
        return LocalDateTime.now().format(TS);
    }

    @jakarta.annotation.PreDestroy
    public void close() {
        try {
            conn.close();
        } catch (SQLException ignored) {
        }
    }
}
