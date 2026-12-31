package com.company.supersetimporter.service;

import com.company.supersetimporter.model.Job;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    private static final Logger LOGGER = LoggerFactory.getLogger(JobStore.class);

    /** Maximum length of the {@code error} column (VARCHAR(2000)). */
    public static final int MAX_ERROR_LENGTH = 2000;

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
                        password VARCHAR(2048),
                        remove_db INTEGER,
                        archive_dir VARCHAR(512),
                        file_name VARCHAR(512),
                        target_name VARCHAR(1000),
                        endpoint VARCHAR(32),
                        lang VARCHAR(8),
                        sync_columns INTEGER DEFAULT 0,
                        sync_metrics INTEGER DEFAULT 0,
                        selection CLOB,
                        db_overrides CLOB,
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
                    "ALTER TABLE jobs ADD COLUMN IF NOT EXISTS lang VARCHAR(8)",
                    "ALTER TABLE jobs ADD COLUMN IF NOT EXISTS sync_columns INTEGER DEFAULT 0",
                    "ALTER TABLE jobs ADD COLUMN IF NOT EXISTS sync_metrics INTEGER DEFAULT 0",
                    "ALTER TABLE jobs ADD COLUMN IF NOT EXISTS selection CLOB",
                    "ALTER TABLE jobs ADD COLUMN IF NOT EXISTS db_overrides CLOB",
                    "ALTER TABLE jobs ALTER COLUMN password SET DATA TYPE VARCHAR(2048)"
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
                    (id, status, base_url, username, password, remove_db, archive_dir,
                     file_name, target_name, endpoint, sync_columns, sync_metrics, selection,
                     db_overrides, error, log, created_at, started_at, finished_at, lang)
                KEY(id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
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
        ps.setString(1, truncate(job.getId(), 64));
        ps.setString(2, truncate(job.getStatus(), 16));
        ps.setString(3, truncate(job.getBaseUrl(), 512));
        ps.setString(4, truncate(job.getUsername(), 128));
        ps.setString(5, truncate(crypto.encrypt(job.getPassword()), 2048));
        ps.setInt(6, job.isRemoveDb() ? 1 : 0);
        ps.setString(7, truncate(job.getArchiveDir(), 512));
        ps.setString(8, truncate(job.getFileName(), 512));
        ps.setString(9, truncate(job.getTargetName(), 1000));
        ps.setString(10, truncate(job.getEndpoint() == null ? "assets" : job.getEndpoint(), 32));
        ps.setInt(11, job.isSyncColumns() ? 1 : 0);
        ps.setInt(12, job.isSyncMetrics() ? 1 : 0);
        ps.setString(13, job.getSelectionJson());
        ps.setString(14, job.getDbOverridesJson());
        ps.setString(15, truncate(job.getError(), MAX_ERROR_LENGTH));
        ps.setString(16, String.join("\n", job.getLog()));
        ps.setString(17, truncate(job.getCreatedAt(), 32));
        ps.setString(18, truncate(job.getStartedAt(), 32));
        ps.setString(19, truncate(job.getFinishedAt(), 32));
        ps.setString(20, truncate(job.getLang(), 8));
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
        String storedPassword = rs.getString("password");
        if (storedPassword != null) {
            try {
                job.setPassword(crypto.decrypt(storedPassword));
            } catch (RuntimeException e) {
                // One undecryptable record must not break the whole job list.
                LOGGER.warn("cannot decrypt password for job {}: {}", job.getId(), e.getMessage());
                job.setPassword(null);
            }
        }
        job.setRemoveDb(rs.getInt("remove_db") == 1);
        job.setArchiveDir(rs.getString("archive_dir"));
        job.setFileName(rs.getString("file_name"));
        job.setTargetName(rs.getString("target_name"));
        String endpoint = rs.getString("endpoint");
        job.setEndpoint(endpoint == null ? "assets" : endpoint);
        job.setLang(rs.getString("lang"));
        job.setSyncColumns(rs.getInt("sync_columns") == 1);
        job.setSyncMetrics(rs.getInt("sync_metrics") == 1);
        job.setSelectionJson(rs.getString("selection"));
        job.setDbOverridesJson(rs.getString("db_overrides"));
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

    /** Cut a string to {@code max} chars, marking truncation with an ellipsis. */
    public static String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        if (max <= 3) {
            return value.substring(0, Math.max(0, max));
        }
        return value.substring(0, max - 3) + "...";
    }

    @jakarta.annotation.PreDestroy
    public void close() {
        try {
            conn.close();
        } catch (SQLException ignored) {
        }
    }
}
