package com.company.supersetimporter.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecretCryptoTest {

    @TempDir
    Path tmp;

    @Test
    void encryptsAndDecrypts() {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        String encrypted = crypto.encrypt("s3cret");
        assertNotEquals("s3cret", encrypted);
        assertTrue(encrypted.startsWith("enc:"));
        assertEquals("s3cret", crypto.decrypt(encrypted));
    }

    @Test
    void passesThroughLegacyPlaintext() {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        assertEquals("plain", crypto.decrypt("plain"));
        assertEquals(null, crypto.decrypt(null));
        assertEquals("", crypto.encrypt(""));
    }

    @Test
    void reusesExistingKey() {
        String keyFile = tmp.resolve("secret.key").toString();
        String encrypted = new SecretCrypto(keyFile).encrypt("value");
        assertEquals("value", new SecretCrypto(keyFile).decrypt(encrypted));
    }

    @Test
    void invalidKeyLengthIsRejectedWithoutOverwriting() throws Exception {
        Path keyFile = tmp.resolve("secret.key");
        byte[] bad = new byte[]{1, 2, 3};
        Files.write(keyFile, bad);

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> new SecretCrypto(keyFile.toString()));
        assertTrue(ex.getMessage().contains("secret key"), ex.getMessage());
        assertArrayEquals(bad, Files.readAllBytes(keyFile));
    }
}
