package io.github.kurkik.offlinelicenses;

import io.github.kurkik.offlinelicenses.internal.AtomicFiles;
import io.github.kurkik.offlinelicenses.internal.Text;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A {@link KeyStore} in a plain text file, one key per line, owner-only where the OS supports it. The keys are not
 * encrypted: prefer the OS keychain where there is one. Thread-safe within one process.
 */
public final class FileKeyStore implements KeyStore {
    private final Path file;
    private final boolean single;

    /**
     * A file holding several keys.
     *
     * @param file the file; created at the first {@link #save}
     */
    public FileKeyStore(Path file) {
        this(file, false);
    }

    private FileKeyStore(Path file, boolean single) {
        this.file = Objects.requireNonNull(file, "file");
        this.single = single;
    }

    /**
     * A file holding at most one key: {@link #save} replaces it.
     *
     * @param file the file
     * @return the store
     */
    public static FileKeyStore single(Path file) {
        return new FileKeyStore(file, true);
    }

    /**
     * The file.
     *
     * @return the path
     */
    public Path file() {
        return file;
    }

    @Override
    public synchronized List<String> keys() throws IOException {
        List<String> keys = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String k = Text.trim(line);
                if (!k.isEmpty() && !keys.contains(k)) {
                    keys.add(k);
                }
            }
        } catch (NoSuchFileException e) {
            return List.of();
        }
        return keys;
    }

    @Override
    public synchronized void save(String key) throws IOException {
        String k = checkKey(key);
        List<String> keys = single ? new ArrayList<>() : new ArrayList<>(keys());
        if (!keys.contains(k)) {
            keys.add(k);
        }
        writeAll(keys);
    }

    @Override
    public synchronized void delete(String key) throws IOException {
        List<String> keys = new ArrayList<>(keys());
        if (keys.remove(Text.trim(key))) {
            writeAll(keys);
        }
    }

    private static String checkKey(String key) {
        String k = Text.trim(Objects.requireNonNull(key, "key"));
        if (k.isEmpty() || k.contains("\n") || k.contains("\r")) {
            throw new IllegalArgumentException("a key must be one non-empty line");
        }
        return k;
    }

    private void writeAll(List<String> keys) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String k : keys) {
            sb.append(k).append('\n');
        }
        AtomicFiles.write(file, sb.toString());
    }

    @Override
    public String toString() {
        return "FileKeyStore[" + file + "]";
    }
}
