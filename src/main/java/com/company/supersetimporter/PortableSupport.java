package com.company.supersetimporter;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;

import javax.swing.JOptionPane;
import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Locale;

/**
 * Helpers for the portable Windows/Linux builds (jpackage app-image).
 *
 * <p>In portable mode all data lives in a {@code data} folder next to the
 * application image (next to {@code SupersetImporter.exe} on Windows or
 * {@code SupersetImporter/bin/SupersetImporter} on Linux), so the whole
 * application folder can be copied to a USB drive and run from any working
 * directory. The browser is opened automatically once the web server is ready.</p>
 */
public final class PortableSupport {

    private static final String DEFAULT_PORT = "8090";

    private static FileChannel lockChannel;
    private static FileLock instanceLock;

    private PortableSupport() {
    }

    /**
     * Portable mode is enabled explicitly via {@code -Dimporter.portable=true}
     * (the jpackage launcher passes it) or implicitly when running from a
     * jpackage launcher.
     */
    public static boolean isPortable() {
        return Boolean.parseBoolean(System.getProperty("importer.portable", "false"))
                || System.getProperty("jpackage.app-path") != null;
    }

    /**
     * Directory that contains the launcher exe (or the app home in tests).
     */
    public static Path resolveAppDir() {
        String appPath = System.getProperty("jpackage.app-path");
        if (appPath != null && !appPath.isBlank()) {
            Path launcher = Path.of(appPath).toAbsolutePath().normalize();
            Path parent = launcher.getParent();
            if (parent != null && parent.getFileName() != null
                    && "bin".equals(parent.getFileName().toString())
                    && parent.getParent() != null) {
                // Linux app-image launcher lives in <app>/bin/<name>; data belongs in <app>/data.
                return parent.getParent();
            }
            return parent != null ? parent : launcher;
        }
        String appDir = System.getProperty("importer.app-dir");
        if (appDir != null && !appDir.isBlank()) {
            return Path.of(appDir).toAbsolutePath().normalize();
        }
        return ProcessHandle.current().info().command()
                .map(command -> Path.of(command).toAbsolutePath().normalize())
                .map(launcher -> launcher.getParent() != null ? launcher.getParent() : launcher)
                .orElseGet(() -> Path.of("").toAbsolutePath().normalize());
    }

    public static Path resolveDataDir() {
        String explicit = System.getProperty("importer.data-dir");
        if (explicit != null && !explicit.isBlank()) {
            return Path.of(explicit).toAbsolutePath().normalize();
        }
        return resolveAppDir().resolve("data").toAbsolutePath().normalize();
    }

    /**
     * Points every importer storage path (and the application log) to the
     * portable {@code data} folder. Explicit {@code -D} overrides are kept.
     */
    public static void configureDataDir() {
        Path dataDir = resolveDataDir();
        Path uploadsDir = dataDir.resolve("uploads");
        Path logsDir = dataDir.resolve("logs");
        try {
            Files.createDirectories(dataDir);
            Files.createDirectories(uploadsDir);
            Files.createDirectories(logsDir);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Не удалось создать папку данных " + dataDir + ": " + e.getMessage(), e);
        }

        setIfAbsent("importer.data-dir", dataDir.toString());
        setIfAbsent("importer.profiles-file", dataDir.resolve("profiles.json").toString());
        setIfAbsent("importer.db-file", dataDir.resolve("importer").toString());
        setIfAbsent("importer.uploads-dir", uploadsDir.toString());
        setIfAbsent("importer.logs-dir", logsDir.toString());
        setIfAbsent("importer.secret-key-file", dataDir.resolve("secret.key").toString());
        setIfAbsent("importer.remember-key-file", dataDir.resolve("remember.key").toString());
        setIfAbsent("importer.auth-hash-file", dataDir.resolve("auth.hash").toString());
        setIfAbsent("logging.file.name", logsDir.resolve("app.log").toString());
        System.out.println("[portable] data directory: " + dataDir);
    }

    private static void setIfAbsent(String key, String value) {
        if (System.getProperty(key) == null) {
            System.setProperty(key, value);
        }
    }

    /**
     * Tries to take an exclusive lock in the data folder. Returns {@code false}
     * when another instance is already running from the same folder.
     */
    public static boolean acquireSingleInstanceLock() {
        Path lockFile = resolveDataDir().resolve("app.lock");
        try {
            lockChannel = FileChannel.open(lockFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            instanceLock = lockChannel.tryLock();
            if (instanceLock == null) {
                closeLockQuietly();
                return false;
            }
            return true;
        } catch (OverlappingFileLockException e) {
            closeLockQuietly();
            return false;
        } catch (IOException e) {
            // If the drive does not support locking, start without the guard.
            closeLockQuietly();
            return true;
        }
    }

    private static void closeLockQuietly() {
        try {
            if (instanceLock != null) {
                instanceLock.release();
            }
        } catch (IOException ignored) {
        }
        try {
            if (lockChannel != null) {
                lockChannel.close();
            }
        } catch (IOException ignored) {
        }
        instanceLock = null;
        lockChannel = null;
    }

    public static int resolvePort(String[] args) {
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if (arg.startsWith("--server.port=")) {
                    Integer port = parsePort(arg.substring("--server.port=".length()));
                    if (port != null) {
                        return port;
                    }
                } else if ("--server.port".equals(arg) && i + 1 < args.length) {
                    Integer port = parsePort(args[i + 1]);
                    if (port != null) {
                        return port;
                    }
                }
            }
        }
        Integer fromProperty = parsePort(System.getProperty("server.port"));
        if (fromProperty != null) {
            return fromProperty;
        }
        Integer fromEnv = parsePort(System.getenv("SERVER_PORT"));
        if (fromEnv != null) {
            return fromEnv;
        }
        return Integer.parseInt(DEFAULT_PORT);
    }

    private static Integer parsePort(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            int port = Integer.parseInt(value.trim());
            return port > 0 && port <= 65535 ? port : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Waits until the already running instance accepts connections, so the
     * browser does not hit a server that is still starting.
     */
    public static void waitForServer(int port, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 300);
                return;
            } catch (IOException e) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    public static boolean openBrowser(String url) {
        try {
            if (Desktop.isDesktopSupported()
                    && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url));
                return true;
            }
        } catch (Exception ignored) {
            // fall through to the OS shell fallback
        }
        try {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (os.contains("win")) {
                new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start();
                return true;
            }
            if (os.contains("linux")) {
                new ProcessBuilder("xdg-open", url).start();
                return true;
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    public static void showStartupError(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String details = root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
        String message = "Не удалось запустить Superset Importer.\n\n" + details;
        if (details.contains("Port") && details.contains("already in use")) {
            message = "Не удалось запустить Superset Importer: порт уже занят другой программой.\n\n"
                    + details + "\n\nЗакройте программу, использующую этот порт, и запустите приложение снова.";
        }
        System.err.println("Startup failed: " + details);
        try {
            if (!GraphicsEnvironment.isHeadless()) {
                JOptionPane.showMessageDialog(null, message,
                        "Superset Importer — ошибка запуска", JOptionPane.ERROR_MESSAGE);
            }
        } catch (Throwable ignored) {
            // console output above is still available
        }
    }

    /**
     * Opens the UI in the default browser once the embedded web server is up.
     */
    public static final class BrowserOpenListener implements ApplicationListener<ApplicationReadyEvent> {

        @Override
        public void onApplicationEvent(ApplicationReadyEvent event) {
            ConfigurableApplicationContext context = event.getApplicationContext();
            if (!context.getEnvironment().getProperty("importer.open-browser", Boolean.class, true)) {
                return;
            }
            int port = resolveRunningPort(context);
            String url = "http://127.0.0.1:" + port + "/";
            if (openBrowser(url)) {
                System.out.println("[portable] opening browser: " + url);
            } else {
                System.err.println("[portable] could not open browser automatically. Open manually: " + url);
            }
        }

        private static int resolveRunningPort(ConfigurableApplicationContext context) {
            if (context instanceof ServletWebServerApplicationContext webContext
                    && webContext.getWebServer() != null
                    && webContext.getWebServer().getPort() > 0) {
                return webContext.getWebServer().getPort();
            }
            Integer configured = parsePort(
                    context.getEnvironment().getProperty("server.port", DEFAULT_PORT));
            return configured != null ? configured : Integer.parseInt(DEFAULT_PORT);
        }
    }
}
