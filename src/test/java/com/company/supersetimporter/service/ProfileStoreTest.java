package com.company.supersetimporter.service;

import com.company.supersetimporter.model.Profile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProfileStoreTest {

    @TempDir
    Path tmp;

    private ProfileStore store() {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        return new ProfileStore(tmp.resolve("profiles.json").toString(), crypto);
    }

    @Test
    void createUpdateRename() throws Exception {
        ProfileStore s = store();

        s.save(new Profile("A", "http://a", "admin", "pass"));
        assertEquals(1, s.list().size());
        assertEquals("pass", s.get("A").getPassword());

        // update baseUrl, blank password keeps the stored one
        Profile u = new Profile("A", "http://a2", "admin", "");
        u.setOriginalName("A");
        s.save(u);
        assertEquals("http://a2", s.get("A").getBaseUrl());
        assertEquals("pass", s.get("A").getPassword());

        // rename A -> B, blank password keeps the stored one
        Profile r = new Profile("B", "http://a2", "admin", "");
        r.setOriginalName("A");
        s.save(r);
        assertNull(s.get("A"));
        assertEquals("pass", s.get("B").getPassword());
        assertEquals(1, s.list().size());

        // change password on existing profile
        Profile u2 = new Profile("B", "http://a2", "admin", "newpass");
        u2.setOriginalName("B");
        s.save(u2);
        assertEquals("newpass", s.get("B").getPassword());
    }

    @Test
    void validationErrors() throws Exception {
        ProfileStore s = store();
        s.save(new Profile("A", "http://a", "admin", "pass"));

        // new profile without password
        assertThrows(IllegalArgumentException.class,
                () -> s.save(new Profile("B", "http://b", "admin", "")));
        // new profile with existing name
        assertThrows(IllegalArgumentException.class,
                () -> s.save(new Profile("A", "http://b", "admin", "p2")));
        // rename to existing name
        Profile r = new Profile("A", "http://a", "admin", "pass");
        r.setOriginalName("B");
        assertThrows(IllegalArgumentException.class, () -> s.save(r));
        // create second profile ok
        s.save(new Profile("B", "http://b", "admin", "p2"));
        // rename A -> B conflicts
        Profile r2 = new Profile("B", "http://a", "admin", "");
        r2.setOriginalName("A");
        assertThrows(IllegalArgumentException.class, () -> s.save(r2));
        assertEquals(2, s.list().size());
    }
}
