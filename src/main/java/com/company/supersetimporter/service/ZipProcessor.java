package com.company.supersetimporter.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Validates Superset dashboard-export ZIP archives: entry count and uncompressed
 * size are bounded to protect against zip bombs.
 */
public final class ZipProcessor {

    private static final int BUFFER = 8192;

    private ZipProcessor() {
    }

    /**
     * Pre-flight validation before a job is queued: the bytes must be a readable
     * ZIP export containing {@code metadata.yaml}, within the size/count limits.
     */
    public static void validate(byte[] zip, int maxEntries, long maxUncompressedBytes) throws IOException {
        if (zip == null || zip.length == 0) {
            throw new IOException("File is empty");
        }
        validateStream(new ByteArrayInputStream(zip), maxEntries, maxUncompressedBytes);
    }

    /** Same pre-flight validation as {@link #validate(byte[], int, long)}, streaming from a file. */
    public static void validate(Path zip, int maxEntries, long maxUncompressedBytes) throws IOException {
        if (zip == null || !Files.isRegularFile(zip)) {
            throw new IOException("File is empty");
        }
        if (Files.size(zip) == 0) {
            throw new IOException("File is empty");
        }
        try (InputStream in = Files.newInputStream(zip)) {
            validateStream(in, maxEntries, maxUncompressedBytes);
        }
    }

    private static void validateStream(InputStream source, int maxEntries, long maxUncompressedBytes)
            throws IOException {
        boolean hasMetadata = false;
        int entries = 0;
        long total = 0;
        byte[] buf = new byte[BUFFER];
        try (ZipInputStream zin = new ZipInputStream(source)) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                entries++;
                if (entries > maxEntries) {
                    throw new IOException("Too many entries in archive (limit " + maxEntries + ")");
                }
                if ("metadata.yaml".equals(stripFirst(entry.getName()))) {
                    hasMetadata = true;
                }
                int r;
                while ((r = zin.read(buf)) > 0) {
                    total += r;
                    if (total > maxUncompressedBytes) {
                        throw new IOException("Archive is too large uncompressed (limit "
                                + (maxUncompressedBytes / (1024 * 1024)) + " MB)");
                    }
                }
                zin.closeEntry();
            }
        } catch (IOException e) {
            if (e.getMessage() != null && (e.getMessage().startsWith("Too many")
                    || e.getMessage().startsWith("Archive is too large"))) {
                throw e;
            }
            throw new IOException("Not a valid ZIP archive: " + e.getMessage(), e);
        }
        if (!hasMetadata) {
            throw new IOException("Not a Superset dashboard export: metadata.yaml not found");
        }
    }

    private static String stripFirst(String name) {
        int i = name.indexOf('/');
        return i < 0 ? name : name.substring(i + 1);
    }

}
