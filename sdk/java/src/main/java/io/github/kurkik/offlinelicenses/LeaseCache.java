package io.github.kurkik.offlinelicenses;

import io.github.kurkik.offlinelicenses.internal.AtomicFiles;
import io.github.kurkik.offlinelicenses.internal.Text;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Lease files of license keys, one per key: {@code lease-<namespace>-<sha256>.json} in a directory shared by every
 * SDK ({@code docs/validating.md}, "Caching"). The file name holds the SHA-256 of the key, never the key. Writes are
 * atomic and owner-only where the OS supports it.
 */
public final class LeaseCache {
    private static final Pattern NAMESPACE = Pattern.compile("[A-Za-z0-9._-]+");

    private final Path directory;
    private final String namespace;

    /**
     * A cache in a directory. Nothing is created until the first write.
     *
     * @param directory the cache directory, such as {@link #defaultDirectory}
     * @param namespace the product's namespace, such as {@code review}; letters, digits, {@code . _ -}
     */
    public LeaseCache(Path directory, String namespace) {
        this.directory = Objects.requireNonNull(directory, "directory");
        this.namespace = checkNamespace(namespace);
    }

    static String checkNamespace(String namespace) {
        if (namespace == null || !NAMESPACE.matcher(namespace).matches()) {
            throw new IllegalArgumentException("namespace must be letters, digits, '.', '_' or '-': " + namespace);
        }
        return namespace;
    }

    /**
     * The cache directory.
     *
     * @return the directory
     */
    public Path directory() {
        return directory;
    }

    /**
     * The namespace in the file names.
     *
     * @return the namespace
     */
    public String namespace() {
        return namespace;
    }

    /**
     * The lowercase hex SHA-256 of a license key after trimming surrounding whitespace.
     *
     * @param licenseKey the key
     * @return 64 hex digits
     */
    public static String keyHash(String licenseKey) {
        return Text.sha256Hex(Text.trim(licenseKey));
    }

    /**
     * The file name for a key: {@code lease-<namespace>-<sha256>.json}.
     *
     * @param namespace the namespace
     * @param licenseKey the key
     * @return the file name
     */
    public static String fileName(String namespace, String licenseKey) {
        return "lease-" + checkNamespace(namespace) + "-" + keyHash(licenseKey) + ".json";
    }

    /**
     * The lease file of a key, whether or not it exists.
     *
     * @param licenseKey the key
     * @return the path
     */
    public Path file(String licenseKey) {
        return directory.resolve(fileName(namespace, licenseKey));
    }

    /**
     * Reads a key's lease file.
     *
     * @param licenseKey the key
     * @return the entry, or empty if there is no file or it isn't a valid lease file (it is replaced at the next
     *     write)
     */
    public Optional<CacheEntry> read(String licenseKey) {
        try {
            return CacheEntry.parse(Files.readString(file(licenseKey), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Writes a key's lease file atomically.
     *
     * @param licenseKey the key
     * @param entry the content
     * @throws IOException if it can't be written
     */
    public void write(String licenseKey, CacheEntry entry) throws IOException {
        AtomicFiles.write(file(licenseKey), entry.toJson() + "\n");
    }

    /**
     * Deletes a key's lease file ({@code licence clear}).
     *
     * @param licenseKey the key
     * @return true if a file was deleted
     * @throws IOException if it exists and can't be deleted
     */
    public boolean delete(String licenseKey) throws IOException {
        try {
            return Files.deleteIfExists(file(licenseKey));
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    /**
     * The default cache directory: the override variable if set, else the product's state directory: macOS
     * {@code ~/Library/Application Support/<app>}, Windows {@code %LOCALAPPDATA%\<app>}, elsewhere
     * {@code $XDG_STATE_HOME/<app>} (default {@code ~/.local/state/<app>}).
     *
     * @param appName the directory name, such as {@code kurkik}
     * @param overrideVariable the environment variable that overrides it, such as {@code KURKIK_CACHE}, or
     *     {@code null}
     * @return the directory (not created)
     */
    public static Path defaultDirectory(String appName, String overrideVariable) {
        return defaultDirectory(appName, overrideVariable, System::getenv, System.getProperty("os.name", ""),
                Paths.get(System.getProperty("user.home", ".")));
    }

    /**
     * {@link #defaultDirectory(String, String)} with the environment, OS name and home directory given, for tests
     * and unusual hosts.
     *
     * @param appName the directory name
     * @param overrideVariable the override variable, or {@code null}
     * @param environment reads environment variables
     * @param osName the {@code os.name} system property
     * @param home the user's home directory
     * @return the directory (not created)
     */
    public static Path defaultDirectory(String appName, String overrideVariable, Function<String, String> environment,
            String osName, Path home) {
        Objects.requireNonNull(appName, "appName");
        if (overrideVariable != null) {
            String override = environment.apply(overrideVariable);
            if (!Text.isBlank(override)) {
                return Paths.get(Text.trim(override));
            }
        }
        String os = osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("mac") || os.startsWith("darwin")) {
            return home.resolve("Library").resolve("Application Support").resolve(appName);
        }
        if (os.startsWith("windows")) {
            String local = environment.apply("LOCALAPPDATA");
            Path base = !Text.isBlank(local) ? Paths.get(local) : home.resolve("AppData").resolve("Local");
            return base.resolve(appName);
        }
        String state = environment.apply("XDG_STATE_HOME");
        Path base = !Text.isBlank(state) && Paths.get(state).isAbsolute()
                ? Paths.get(state) : home.resolve(".local").resolve("state");
        return base.resolve(appName);
    }

    @Override
    public String toString() {
        return "LeaseCache[" + directory + ", " + namespace + "]";
    }
}
