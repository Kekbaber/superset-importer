package com.company.supersetimporter.service;

import com.company.supersetimporter.model.Profile;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

/**
 * Profiles stored as JSON on disk. Passwords are never returned by the API
 * (see {@code Profile.password}) and are encrypted at rest with
 * {@link SecretCrypto}.
 */
@Service
public class ProfileStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProfileStore.class);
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
                try {
                    result.add(new Profile(s.name(), s.baseUrl(), s.username(),
                            crypto.decrypt(s.password())));
                } catch (RuntimeException e) {
                    LOGGER.warn("skipping profile '{}': cannot decrypt password: {}",
                            s.name(), e.getMessage());
                }
            }
            return result;
        } catch (IOException e) {
            // Never silently return an empty list: the next save() would wipe the file.
            throw new IllegalStateException("cannot read profiles file " + file + ": "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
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
        if (name.length() > 128) {
            throw new IllegalArgumentException("profile name is too long (max 128 characters)");
        }
        if (name.chars().anyMatch(c -> c == '/' || c == '\\' || Character.isISOControl(c))) {
            throw new IllegalArgumentException(
                    "profile name must not contain '/', '\\' or control characters");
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
        Path parent = abs.getParent();
        if (parent == null) {
            parent = Path.of(".").toAbsolutePath();
        }
        Files.createDirectories(parent);
        List<StoredProfile> stored = new ArrayList<>();
        for (Profile p : list) {
            stored.add(new StoredProfile(p.getName(), p.getBaseUrl(), p.getUsername(),
                    crypto.encrypt(p.getPassword())));
        }
        // Write to a temp file in the same directory, restrict its permissions,
        // then atomically replace the target so a crash cannot leave half a file.
        Path tmp = Files.createTempFile(parent, abs.getFileName().toString(), ".tmp");
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), stored);
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            } catch (Exception ignored) {
                // non-POSIX filesystem (Windows)
            }
            try {
                Files.move(tmp, abs, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
            throw e;
        }
    }
}
