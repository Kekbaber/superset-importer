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
        return decode(readStored()).profiles();
    }

    private List<StoredProfile> readStored() {
        if (!Files.exists(file)) {
            return new ArrayList<>();
        }
        try {
            List<StoredProfile> stored = mapper.readValue(file.toFile(),
                    new TypeReference<List<StoredProfile>>() {
                    });
            return stored == null ? new ArrayList<>() : new ArrayList<>(stored);
        } catch (IOException e) {
            // Never silently return an empty list: the next save() would wipe the file.
            throw new IllegalStateException("cannot read profiles file " + file + ": "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
        }
    }

    private record Decoded(List<Profile> profiles, List<StoredProfile> undecryptable) {
    }

    private Decoded decode(List<StoredProfile> stored) {
        List<Profile> result = new ArrayList<>();
        List<StoredProfile> undecryptable = new ArrayList<>();
        for (StoredProfile s : stored) {
            try {
                result.add(new Profile(s.name(), s.baseUrl(), s.username(),
                        crypto.decrypt(s.password())));
            } catch (RuntimeException e) {
                LOGGER.warn("skipping profile '{}': cannot decrypt password: {}",
                        s.name(), e.getMessage());
                undecryptable.add(s);
            }
        }
        return new Decoded(result, undecryptable);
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

        List<StoredProfile> stored = readStored();
        Decoded decoded = decode(stored);
        List<Profile> list = decoded.profiles();
        // Profiles whose passwords cannot be decrypted (e.g. after a wrong secret.key)
        // are hidden from the UI, but must survive saves/deletes of other profiles.
        List<StoredProfile> undecryptable = new ArrayList<>(decoded.undecryptable());
        String password = p.getPassword();

        if (original.isEmpty()) {
            // Create a new profile; the name must not be taken.
            if (hasStoredName(stored, name)) {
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
            if (!original.equals(name) && hasStoredName(stored, name)) {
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
            list.removeIf(x -> java.util.Objects.equals(x.getName(), original));
            list.removeIf(x -> java.util.Objects.equals(x.getName(), name));
        }

        p.setName(name);
        p.setPassword(password);
        p.setOriginalName(null);
        list.add(p);
        writeProfiles(list, undecryptable);
    }

    public synchronized void delete(String name) throws IOException {
        List<StoredProfile> stored = readStored();
        Decoded decoded = decode(stored);
        List<Profile> list = decoded.profiles();
        list.removeIf(x -> java.util.Objects.equals(x.getName(), name));
        List<StoredProfile> undecryptable = new ArrayList<>(decoded.undecryptable());
        undecryptable.removeIf(x -> java.util.Objects.equals(x.name(), name));
        writeProfiles(list, undecryptable);
    }

    private static boolean hasStoredName(List<StoredProfile> stored, String name) {
        return stored.stream().anyMatch(x -> java.util.Objects.equals(x.name(), name));
    }

    private void writeProfiles(List<Profile> list, List<StoredProfile> undecryptable) throws IOException {
        List<StoredProfile> stored = new ArrayList<>();
        for (Profile p : list) {
            stored.add(new StoredProfile(p.getName(), p.getBaseUrl(), p.getUsername(),
                    crypto.encrypt(p.getPassword())));
        }
        stored.addAll(undecryptable);
        writeStored(stored);
    }

    private void writeStored(List<StoredProfile> stored) throws IOException {
        Path abs = file.toAbsolutePath();
        Path parent = abs.getParent();
        if (parent == null) {
            parent = Path.of(".").toAbsolutePath();
        }
        Files.createDirectories(parent);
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
