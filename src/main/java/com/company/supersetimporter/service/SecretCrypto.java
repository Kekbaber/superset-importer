package com.company.supersetimporter.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Encrypts secrets (passwords) at rest with AES-GCM. The key is generated on
 * first start and kept in {@code ./data/secret.key} (permissions 600 on POSIX).
 * Values are stored as {@code enc:<base64(iv || ciphertext)>}; legacy plaintext
 * values are returned as-is so existing data keeps working.
 */
@Component
public class SecretCrypto {

    private static final String PREFIX = "enc:";
    private static final int KEY_LEN = 32;
    private static final int IV_LEN = 12;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public SecretCrypto(@Value("${importer.secret-key-file:./data/secret.key}") String keyFile) {
        this.key = new SecretKeySpec(loadOrCreateKey(Path.of(keyFile).toAbsolutePath().normalize()), "AES");
    }

    private byte[] loadOrCreateKey(Path path) {
        try {
            if (Files.exists(path)) {
                byte[] k = Files.readAllBytes(path);
                if (k.length != KEY_LEN) {
                    // Never overwrite a damaged key: existing passwords would become
                    // undecryptable forever. Fail loudly so the admin can restore it.
                    throw new IllegalStateException("invalid secret key file " + path
                            + ": expected " + KEY_LEN + " bytes, got " + k.length);
                }
                return k;
            }
            byte[] k = new byte[KEY_LEN];
            random.nextBytes(k);
            AtomicFile.write(path, k);
            return k;
        } catch (Exception e) {
            throw new RuntimeException("cannot load/create secret key: " + e.getMessage(), e);
        }
    }

    public String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) {
            return plain;
        }
        try {
            byte[] iv = new byte[IV_LEN];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new RuntimeException("encryption failed: " + e.getMessage(), e);
        }
    }

    public String decrypt(String stored) {
        if (stored == null || !stored.startsWith(PREFIX)) {
            return stored; // legacy plaintext or empty
        }
        try {
            byte[] all = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            byte[] iv = new byte[IV_LEN];
            System.arraycopy(all, 0, iv, 0, IV_LEN);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] pt = cipher.doFinal(all, IV_LEN, all.length - IV_LEN);
            return new String(pt, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException("decryption failed: " + e.getMessage(), e);
        }
    }
}
