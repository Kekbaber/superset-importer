package com.company.supersetimporter.service;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZipProcessorTest {

    private static byte[] sampleZip() throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            z.putNextEntry(new ZipEntry("exp/metadata.yaml"));
            z.write("version: 1.0.0\ntype: Dashboard\n".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("exp/databases/db.yaml"));
            z.write("database_name: db\n".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("exp/dashboards/d.yaml"));
            z.write("dashboard_title: d\n".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        return bos.toByteArray();
    }

    @Test
    void validateAcceptsExport() throws IOException {
        ZipProcessor.validate(sampleZip(), 100, 10_000_000);
    }

    @Test
    void validateRejectsMissingMetadata() throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            z.putNextEntry(new ZipEntry("exp/other.yaml"));
            z.write("x: 1\n".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        assertThrows(IOException.class,
                () -> ZipProcessor.validate(bos.toByteArray(), 100, 10_000_000));
    }

    @Test
    void validateRejectsTooManyEntries() throws IOException {
        assertThrows(IOException.class,
                () -> ZipProcessor.validate(sampleZip(), 2, 10_000_000));
    }

    @Test
    void validateRejectsOversizedArchive() throws IOException {
        assertThrows(IOException.class,
                () -> ZipProcessor.validate(sampleZip(), 100, 10));
    }

    @Test
    void validateRejectsPathTraversalAndAbsoluteEntryNames() throws IOException {
        for (String unsafe : new String[]{
                "exp/../evil.yaml",
                "/tmp/evil.yaml",
                "exp\\..\\evil.yaml",
                "C:/evil.yaml"}) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (ZipOutputStream z = new ZipOutputStream(bos)) {
                z.putNextEntry(new ZipEntry("exp/metadata.yaml"));
                z.write("version: 1.0.0\ntype: Dashboard\n".getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
                z.putNextEntry(new ZipEntry(unsafe));
                z.write("x: 1\n".getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
            assertThrows(IOException.class,
                    () -> ZipProcessor.validate(bos.toByteArray(), 100, 10_000_000),
                    "must reject unsafe entry: " + unsafe);
        }
    }
}
