package io.github.kurkik.offlinelicenses;

import java.util.Objects;

/** The outcome of {@link Licensing#set}: whether the key was stored. */
public sealed interface SetResult {

    /**
     * Whether the key was stored.
     *
     * @return true for {@link Stored} and {@link StoredWithoutLease}
     */
    boolean stored();

    /**
     * Stored: an offline key that passed the check, or a license key whose new lease passed it.
     *
     * @param lease the lease
     * @param offlineKey true if the key was an offline key
     */
    record Stored(Lease lease, boolean offlineKey) implements SetResult {
        /**
         * Checks the arguments.
         *
         * @param lease the lease
         * @param offlineKey whether it was an offline key
         */
        public Stored {
            Objects.requireNonNull(lease, "lease");
        }

        @Override
        public boolean stored() {
            return true;
        }
    }

    /**
     * Stored, but the server could not be reached; the lease is fetched at the next check.
     *
     * @param answer what happened
     */
    record StoredWithoutLease(LeaseResponse.Unavailable answer) implements SetResult {
        @Override
        public boolean stored() {
            return true;
        }
    }

    /**
     * Not stored: the offline key, or the lease the server issued, failed the check.
     *
     * @param reason why
     * @param lease the lease if its signature verified, else {@code null}
     */
    record Invalid(Reason reason, Lease lease) implements SetResult {
        @Override
        public boolean stored() {
            return false;
        }
    }

    /**
     * Not stored: the server answered {@code 400}, or the key's prefix is not accepted (error {@code unknown_prefix},
     * decided without asking the server).
     *
     * @param error the error code, or {@code null}
     */
    record Rejected(String error) implements SetResult {
        @Override
        public boolean stored() {
            return false;
        }
    }

    /**
     * Not stored: the server answered {@code 403}; any cached lease of the key was deleted.
     *
     * @param error the error code, normally {@code no_access}
     */
    record NoAccess(String error) implements SetResult {
        @Override
        public boolean stored() {
            return false;
        }
    }
}
