package io.github.kurkik.offlinelicenses;

import io.github.kurkik.offlinelicenses.internal.AtomicFiles;
import io.github.kurkik.offlinelicenses.internal.Text;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * The latest time a check passed, kept in {@code last-seen-<namespace>} (one line, Unix seconds), so that setting the
 * clock back fails the check with {@link Reason#CLOCK_SET_BACK}. Written at most once an hour.
 */
public final class LastSeen {
    /** How often the file is written at most: 1 hour. */
    public static final Duration WRITE_INTERVAL = Duration.ofHours(1);

    private final Path file;

    /**
     * The record of a namespace in a directory.
     *
     * @param directory the cache directory
     * @param namespace the product's namespace
     */
    public LastSeen(Path directory, String namespace) {
        this(directory.resolve(fileName(namespace)));
    }

    /**
     * A record in any file (a product that keeps it elsewhere, such as in its settings directory).
     *
     * @param file the file
     */
    public LastSeen(Path file) {
        this.file = Objects.requireNonNull(file, "file");
    }

    /**
     * The file name: {@code last-seen-<namespace>}.
     *
     * @param namespace the namespace
     * @return the file name
     */
    public static String fileName(String namespace) {
        return "last-seen-" + LeaseCache.checkNamespace(namespace);
    }

    /**
     * The file.
     *
     * @return the path
     */
    public Path file() {
        return file;
    }

    /**
     * Reads the record.
     *
     * @return the latest time a check passed, or empty if there is no readable record
     */
    public Optional<Instant> read() {
        try {
            String s = Text.trim(Files.readString(file, StandardCharsets.UTF_8));
            return Optional.of(Instant.ofEpochSecond(Long.parseLong(s)));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Records that a check passed at {@code now}: writes {@code now} if there is no record or the record is at least
     * {@link #WRITE_INTERVAL} older. A record ahead of {@code now} is kept (the maximum wins).
     *
     * @param now the time the check passed
     * @return true if the file was written
     * @throws IOException if it can't be written
     */
    public boolean record(Instant now) throws IOException {
        Optional<Instant> previous = read();
        if (previous.isPresent() && now.getEpochSecond() - previous.get().getEpochSecond() < WRITE_INTERVAL.getSeconds()) {
            return false;
        }
        AtomicFiles.write(file, now.getEpochSecond() + "\n");
        return true;
    }

    /**
     * Deletes the record (for example after moving a cache from a machine whose clock was ahead).
     *
     * @return true if a file was deleted
     * @throws IOException if it exists and can't be deleted
     */
    public boolean delete() throws IOException {
        return Files.deleteIfExists(file);
    }

    @Override
    public String toString() {
        return "LastSeen[" + file + "]";
    }
}
