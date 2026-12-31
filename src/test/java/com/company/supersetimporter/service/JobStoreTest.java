package com.company.supersetimporter.service;

import com.company.supersetimporter.model.Job;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobStoreTest {

    @TempDir
    Path tmp;

    @Test
    void oversizedErrorIsTruncatedBeforePersisting() {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        try {
            Job job = new Job();
            job.setId(UUID.randomUUID().toString());
            job.setStatus("ERROR");
            job.setEndpoint("assets");
            job.setCreatedAt(JobStore.now());
            String huge = "e".repeat(5000);
            job.setError(huge);

            store.update(job);
            Job loaded = store.get(job.getId());

            assertEquals(JobStore.MAX_ERROR_LENGTH, loaded.getError().length());
            assertTrue(loaded.getError().endsWith("..."), loaded.getError());
        } finally {
            store.close();
        }
    }

    @Test
    void longFieldsAreTruncatedAndLongPasswordFits() {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        try {
            Job job = new Job();
            job.setId(UUID.randomUUID().toString());
            job.setStatus("QUEUED");
            job.setEndpoint("assets");
            job.setBaseUrl("http://x/" + "a".repeat(2000));
            job.setUsername("u".repeat(500));
            job.setFileName("f".repeat(5000));
            job.setTargetName("t".repeat(2000));
            job.setPassword("p".repeat(1000));
            job.setCreatedAt(JobStore.now());
            store.update(job);

            Job loaded = store.get(job.getId());
            assertNotNull(loaded);
            assertEquals(512, loaded.getBaseUrl().length());
            assertEquals(128, loaded.getUsername().length());
            assertEquals(512, loaded.getFileName().length());
            assertEquals(1000, loaded.getTargetName().length());
            assertEquals("p".repeat(1000), loaded.getPassword());
        } finally {
            store.close();
        }
    }

    @Test
    void jobLanguageIsPersistedAndMissingLanguageStaysNull() {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        JobStore store = new JobStore(tmp.resolve("importer").toString(), crypto);
        try {
            Job job = new Job();
            job.setId(UUID.randomUUID().toString());
            job.setStatus("DONE");
            job.setEndpoint("assets");
            job.setLang("en");
            job.setCreatedAt(JobStore.now());
            store.update(job);
            assertEquals("en", store.get(job.getId()).getLang());

            Job old = new Job();
            old.setId(UUID.randomUUID().toString());
            old.setStatus("DONE");
            old.setEndpoint("assets");
            old.setCreatedAt(JobStore.now());
            store.update(old);
            assertNull(store.get(old.getId()).getLang());
        } finally {
            store.close();
        }
    }

    @Test
    void undecryptableJobPasswordDoesNotBreakList() throws Exception {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        Path db = tmp.resolve("importer").toAbsolutePath();
        JobStore store = new JobStore(db.toString(), crypto);
        try {
            Job job = new Job();
            job.setId(UUID.randomUUID().toString());
            job.setStatus("DONE");
            job.setEndpoint("assets");
            job.setPassword("secret");
            job.setCreatedAt(JobStore.now());
            store.update(job);

            try (Connection c = DriverManager.getConnection(
                    "jdbc:h2:file:" + db + ";DB_CLOSE_ON_EXIT=FALSE");
                 Statement st = c.createStatement()) {
                st.executeUpdate("UPDATE jobs SET password='enc:AAAA' WHERE id='" + job.getId() + "'");
            }

            Job loaded = store.get(job.getId());
            assertNotNull(loaded);
            assertNull(loaded.getPassword());
            assertEquals(1, store.list(10).size());
        } finally {
            store.close();
        }
    }
}
