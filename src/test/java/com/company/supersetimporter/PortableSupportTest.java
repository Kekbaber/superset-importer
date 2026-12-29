package com.company.supersetimporter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortableSupportTest {

    private static final List<String> KEYS = List.of(
            "jpackage.app-path", "importer.app-dir", "importer.data-dir",
            "importer.profiles-file", "importer.db-file", "importer.uploads-dir",
            "importer.logs-dir", "importer.secret-key-file", "importer.remember-key-file",
            "importer.auth-hash-file", "logging.file.name", "server.port");

    private final Map<String, String> saved = new LinkedHashMap<>();

    @TempDir
    Path tmp;

    @BeforeEach
    void saveProperties() {
        for (String key : KEYS) {
            saved.put(key, System.getProperty(key));
            System.clearProperty(key);
        }
    }

    @AfterEach
    void restoreProperties() {
        saved.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
    }

    @Test
    void resolvesAppDirFromLauncherPath() {
        System.setProperty("jpackage.app-path", tmp.resolve("SupersetImporter.exe").toString());
        assertEquals(tmp.toAbsolutePath().normalize(), PortableSupport.resolveAppDir());
    }

    @Test
    void resolvesAppDirFromLinuxBinLauncherPath() {
        Path launcher = tmp.resolve("SupersetImporter").resolve("bin").resolve("SupersetImporter");
        System.setProperty("jpackage.app-path", launcher.toString());
        assertEquals(tmp.resolve("SupersetImporter").toAbsolutePath().normalize(),
                PortableSupport.resolveAppDir());
    }

    @Test
    void configuresAllPathsNextToExecutable() throws Exception {
        System.setProperty("importer.app-dir", tmp.toString());
        PortableSupport.configureDataDir();

        Path data = tmp.resolve("data").toAbsolutePath().normalize();
        assertEquals(data.resolve("profiles.json").toString(),
                System.getProperty("importer.profiles-file"));
        assertEquals(data.resolve("importer").toString(),
                System.getProperty("importer.db-file"));
        assertEquals(data.resolve("uploads").toString(),
                System.getProperty("importer.uploads-dir"));
        assertEquals(data.resolve("logs").toString(),
                System.getProperty("importer.logs-dir"));
        assertEquals(data.resolve("secret.key").toString(),
                System.getProperty("importer.secret-key-file"));
        assertEquals(data.resolve("remember.key").toString(),
                System.getProperty("importer.remember-key-file"));
        assertEquals(data.resolve("auth.hash").toString(),
                System.getProperty("importer.auth-hash-file"));
        assertEquals(data.resolve("logs").resolve("app.log").toString(),
                System.getProperty("logging.file.name"));
        assertTrue(Files.isDirectory(data.resolve("uploads")));
        assertTrue(Files.isDirectory(data.resolve("logs")));
    }

    @Test
    void keepsExplicitPathOverrides() {
        System.setProperty("importer.data-dir", tmp.resolve("custom-data").toString());
        System.setProperty("importer.db-file", tmp.resolve("other-db").toString());
        PortableSupport.configureDataDir();

        assertEquals(tmp.resolve("other-db").toString(), System.getProperty("importer.db-file"));
        assertEquals(tmp.resolve("custom-data").resolve("profiles.json").toString(),
                System.getProperty("importer.profiles-file"));
    }

    @Test
    void resolvesPortFromArgsThenProperty() {
        assertEquals(9123, PortableSupport.resolvePort(new String[]{"--server.port=9123"}));
        assertEquals(9124, PortableSupport.resolvePort(new String[]{"--server.port", "9124"}));
        System.setProperty("server.port", "9222");
        assertEquals(9222, PortableSupport.resolvePort(new String[0]));
    }
}
