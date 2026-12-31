package com.company.supersetimporter.service;

import com.company.supersetimporter.model.Profile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

        // path separators / control characters are not allowed in profile names
        assertThrows(IllegalArgumentException.class,
                () -> s.save(new Profile("bad/name", "http://c", "admin", "p")));
        assertThrows(IllegalArgumentException.class,
                () -> s.save(new Profile("bad\\name", "http://c", "admin", "p")));
        // regular special characters are still fine
        s.save(new Profile("Профиль (test) #1", "http://c", "admin", "p"));
        assertEquals(3, s.list().size());
    }

    @Test
    void corruptedProfilesFileIsNotOverwritten() throws Exception {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        Path file = tmp.resolve("profiles.json");
        String broken = "{not valid json";
        Files.writeString(file, broken);
        ProfileStore s = new ProfileStore(file.toString(), crypto);

        assertThrows(IllegalStateException.class, s::list);
        assertThrows(IllegalStateException.class,
                () -> s.save(new Profile("A", "http://a", "admin", "pass")));
        assertThrows(IllegalStateException.class, () -> s.delete("A"));
        assertEquals(broken, Files.readString(file));
    }

    @Test
    void saveLeavesNoTempFiles() throws Exception {
        ProfileStore s = store();
        s.save(new Profile("A", "http://a", "admin", "pass"));
        try (var files = Files.list(tmp)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")));
        }
    }

    @Test
    void undecryptableProfileIsPreservedWhenSavingOrDeletingAnother() throws Exception {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        Path file = tmp.resolve("profiles.json");
        String goodEnc = crypto.encrypt("pass");
        Files.writeString(file, """
                [
                  {"name":"bad","baseUrl":"http://b","username":"u","password":"enc:AAAA"},
                  {"name":"good","baseUrl":"http://g","username":"u","password":"%s"}
                ]
                """.formatted(goodEnc));
        ProfileStore s = new ProfileStore(file.toString(), crypto);

        s.save(new Profile("new", "http://n", "u", "newpass"));
        String afterSave = Files.readString(file);
        assertTrue(afterSave.contains("\"name\" : \"bad\""), afterSave);
        assertTrue(afterSave.contains("\"password\" : \"enc:AAAA\""), afterSave);
        assertEquals(2, s.list().size());
        assertEquals("newpass", s.get("new").getPassword());
        assertEquals("pass", s.get("good").getPassword());

        s.delete("good");
        String afterDelete = Files.readString(file);
        assertTrue(afterDelete.contains("\"name\" : \"bad\""), afterDelete);
        assertTrue(afterDelete.contains("\"password\" : \"enc:AAAA\""), afterDelete);
        assertNull(s.get("good"));
        assertEquals(1, s.list().size());
    }

    @Test
    void undecryptableProfileDoesNotBreakList() throws Exception {
        SecretCrypto crypto = new SecretCrypto(tmp.resolve("secret.key").toString());
        Path file = tmp.resolve("profiles.json");
        String goodEnc = crypto.encrypt("pass");
        Files.writeString(file, """
                [
                  {"name":"bad","baseUrl":"http://b","username":"u","password":"enc:AAAA"},
                  {"name":"good","baseUrl":"http://g","username":"u","password":"%s"}
                ]
                """.formatted(goodEnc));
        ProfileStore s = new ProfileStore(file.toString(), crypto);

        List<Profile> list = s.list();
        assertEquals(1, list.size());
        assertEquals("good", list.get(0).getName());
        assertEquals("pass", list.get(0).getPassword());
    }
}
