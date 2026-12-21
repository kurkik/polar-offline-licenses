package io.github.kurkik.offlinelicenses;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Where a key came from ({@code docs/validating.md}, "Where keys come from").
 *
 * @param kind which of the four sources
 * @param name the environment variable, or {@code key store}
 * @param offlineKey true for an offline key, false for a license key (whose lease is cached)
 * @param file the file named by a {@link Kind#LEASE_FILE} variable, or the lease file of a license key; else
 *     {@code null}
 */
public record Source(Kind kind, String name, boolean offlineKey, Path file) {

    /** The four sources, in the order they are checked. */
    public enum Kind {
        /** 1: an offline key in an environment variable. */
        LEASE_VARIABLE,
        /** 2: a file holding an offline key, named by an environment variable. */
        LEASE_FILE,
        /** 3: a license key in an environment variable. */
        KEY_VARIABLE,
        /** 4: a key the user stored ({@code licence set}), either kind. */
        KEY_STORE
    }

    /**
     * Checks the arguments.
     *
     * @param kind the kind
     * @param name the name
     * @param offlineKey whether it is an offline key
     * @param file the file, or {@code null}
     */
    public Source {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(name, "name");
    }

    @Override
    public String toString() {
        return name + (file != null ? " (" + file + ")" : "");
    }
}
