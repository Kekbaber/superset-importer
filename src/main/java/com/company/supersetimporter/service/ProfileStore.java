package com.company.supersetimporter.service;

import com.company.supersetimporter.model.Profile;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Profiles stored as JSON on disk. Passwords are never returned by the API
 * (see {@code Profile.password}) and are encrypted at rest with
 * {@link SecretCrypto}.
 */
@Service
public class ProfileStore {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Path file;
    private final SecretCrypto crypto;

    /** On-disk representation: password is stored encrypted. */
    private record StoredProfile(String name, String baseUrl, String username, String password) {
    }

    public ProfileStore(@Value("${importer.profiles-file:./data/profiles.json}") String path,
                        SecretCrypto crypto) {
        this.file = Path.of(path).toAbsolutePath().normalize();
        this.crypto = crypto;
    }

    public synchronized List<Profile> list() {
        if (!Files.exists(file)) {
            return new ArrayList<>();
        }
        try {
            List<StoredProfile> stored = mapper.readValue(file.toFile(),
                    new TypeReference<List<StoredProfile>>() {
                    });
            List<Profile> result = new ArrayList<>();
            for (StoredProfile s : stored) {
                result.add(new Profile(s.name(), s.baseUrl(), s.username(), crypto.decrypt(s.password())));
            }
            return result;
        } catch (IOException e) {
            return new ArrayList<>();
        }
    }

    public synchronized Profile get(String name) {
        return list().stream().filter(p -> p.getName().equals(name)).findFirst().orElse(null);
    }

    public synchronized void save(Profile p) throws IOException {
        String name = p.getName() == null ? "" : p.getName().trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("profile name is required");
        }
        if (p.getBaseUrl() == null || p.getBaseUrl().isBlank()) {
            throw new IllegalArgumentException("base URL is required");
        }
        if (p.getUsername() == null || p.getUsername().isBlank()) {
            throw new IllegalArgumentException("username is required");
        }
        String original = p.getOriginalName() == null ? "" : p.getOriginalName().trim();

        List<Profile> list = list();
        Profile sameName = list.stream()
                .filter(x -> x.getName().equals(name))
                .findFirst().orElse(null);
        String password = p.getPassword();

        if (original.isEmpty()) {
            // Create a new profile; the name must not be taken.
            if (sameName != null) {
                throw new IllegalArgumentException("profile with name '" + name + "' already exists");
            }
            if (password == null || password.isEmpty()) {
                throw new IllegalArgumentException("password is required");
            }
        } else {
            Profile source = list.stream()
                    .filter(x -> x.getName().equals(original))
                    .findFirst().orElse(null);
            if (source == null) {
                throw new IllegalArgumentException("profile not found: " + original);
            }
            if (!original.equals(name) && sameName != null) {
                throw new IllegalArgumentException("profile with name '" + name + "' already exists");
            }
            if (password == null || password.isEmpty()) {
                // Blank password on update/rename keeps the stored one.
                password = source.getPassword();
            }
            if (password == null || password.isEmpty()) {
                throw new IllegalArgumentException("password is required");
            }
            // Remove the old profile (rename) / old version (update).
            list.removeIf(x -> x.getName().equals(original));
            list.removeIf(x -> x.getName().equals(name));
        }

        p.setName(name);
        p.setPassword(password);
        p.setOriginalName(null);
        list.add(p);
        write(list);
    }

    public synchronized void delete(String name) throws IOException {
        List<Profile> list = list();
        list.removeIf(x -> x.getName().equals(name));
        write(list);
    }

    private void write(List<Profile> list) throws IOException {
        Path abs = file.toAbsolutePath();
        if (abs.getParent() != null) {
            Files.createDirectories(abs.getParent());
        }
        List<StoredProfile> stored = new ArrayList<>();
        for (Profile p : list) {
            stored.add(new StoredProfile(p.getName(), p.getBaseUrl(), p.getUsername(),
                    crypto.encrypt(p.getPassword())));
        }
        // Restrict permissions on POSIX so the file is not world-readable.
        mapper.writerWithDefaultPrettyPrinter().writeValue(abs.toFile(), stored);
        try {
            Files.setPosixFilePermissions(abs, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (Exception ignored) {
            // non-POSIX filesystem
        }
    }
}
