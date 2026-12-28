package com.company.supersetimporter.service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Rewrites a Superset dashboard-export ZIP in memory:
 * <ul>
 *   <li>optionally changes {@code metadata.yaml} {@code type} to {@code assets};</li>
 *   <li>optionally drops the {@code databases/} entries (so the target DB is left untouched).</li>
 * </ul>
 * Entry count and uncompressed size are bounded to protect against zip bombs.
 */
public final class ZipProcessor {

    private static final int BUFFER = 8192;

    private ZipProcessor() {
    }

    public static byte[] process(byte[] zip, boolean changeType, boolean removeDb,
                                 int maxEntries, long maxUncompressedBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zip));
             ZipOutputStream zout = new ZipOutputStream(bos)) {

            ZipEntry entry;
            int entries = 0;
            long total = 0;
            byte[] buf = new byte[BUFFER];

            while ((entry = zin.getNextEntry()) != null) {
                entries++;
                if (entries > maxEntries) {
                    throw new IOException("Too many entries in archive (limit " + maxEntries + ")");
                }
                String name = entry.getName();
                String rel = stripFirst(name);

                if (removeDb && rel.startsWith("databases/")) {
                    zin.closeEntry();
                    continue;
                }

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                int r;
                while ((r = zin.read(buf)) > 0) {
                    total += r;
                    if (total > maxUncompressedBytes) {
                        throw new IOException("Archive is too large uncompressed (limit "
                                + (maxUncompressedBytes / (1024 * 1024)) + " MB)");
                    }
                    out.write(buf, 0, r);
                }
                byte[] content = out.toByteArray();
                if (changeType && "metadata.yaml".equals(rel)) {
                    content = changeMetadataType(new String(content, StandardCharsets.UTF_8))
                            .getBytes(StandardCharsets.UTF_8);
                }

                zout.putNextEntry(new ZipEntry(name));
                zout.write(content);
                zout.closeEntry();
                zin.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    /**
     * Pre-flight validation before a job is queued: the bytes must be a readable
     * ZIP export containing {@code metadata.yaml}, within the size/count limits.
     */
    public static void validate(byte[] zip, int maxEntries, long maxUncompressedBytes) throws IOException {
        if (zip == null || zip.length == 0) {
            throw new IOException("File is empty");
        }
        boolean hasMetadata = false;
        int entries = 0;
        long total = 0;
        byte[] buf = new byte[BUFFER];
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zip))) {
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

    private static String changeMetadataType(String content) {
        // Replace any `type: ...` line (multiline) with `type: assets`, byte-for-byte otherwise.
        return content.replaceAll("(?m)^type:.*$", "type: assets");
    }
}
