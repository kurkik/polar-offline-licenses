package io.github.kurkik.offlinelicenses;

import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The result of {@link Licensing#check()}: the keys that passed and the sources that were skipped, with why. Products
 * use it to unlock features, print the holder line and explain {@code licence status}.
 *
 * @param checkedAt when the check ran
 * @param licenses the keys that passed the check, in source order; {@link Licensing#check()} stops at the first
 * @param skipped the sources that were tried and failed, in source order
 */
public record LicenseStatus(Instant checkedAt, List<License> licenses, List<Skipped> skipped) {

    /**
     * Copies the lists.
     *
     * @param checkedAt when the check ran
     * @param licenses the passing keys
     * @param skipped the skipped sources
     */
    public LicenseStatus {
        Objects.requireNonNull(checkedAt, "checkedAt");
        licenses = List.copyOf(licenses);
        skipped = List.copyOf(skipped);
    }

    /**
     * A key that passed the check.
     *
     * @param source where it came from
     * @param lease its lease
     * @param endingSoon true for an offline key within {@code ENDING_SOON} of its {@code exp}: the holder line should
     *     say "offline key ends on …"
     */
    public record License(Source source, Lease lease, boolean endingSoon) {
        /**
         * Checks the arguments.
         *
         * @param source the source
         * @param lease the lease
         * @param endingSoon whether it ends soon
         */
        public License {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(lease, "lease");
        }
    }

    /**
     * A source that held a key which can't be used now.
     *
     * @param source where it came from
     * @param detail what went wrong, in English, for {@code licence status} and logs
     * @param reason why its offline key or cached lease failed the check, or {@code null} (no lease, unreadable file,
     *     prefix not accepted)
     * @param lease the lease, if its signature verified (so a product can say "expired on …"), else {@code null}
     * @param lastResult for a license key, what the server answered last, or {@code null}
     */
    public record Skipped(Source source, String detail, Reason reason, Lease lease, LastResult lastResult) {
        /**
         * Checks the arguments.
         *
         * @param source the source
         * @param detail the detail
         * @param reason the reason, or {@code null}
         * @param lease the lease, or {@code null}
         * @param lastResult the last result, or {@code null}
         */
        public Skipped {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(detail, "detail");
        }
    }

    /**
     * Whether any key passed the check.
     *
     * @return true if licensed
     */
    public boolean licensed() {
        return !licenses.isEmpty();
    }

    /**
     * The first key that passed.
     *
     * @return the license, or empty
     */
    public Optional<License> license() {
        return licenses.stream().findFirst();
    }

    /**
     * The lease of the first key that passed.
     *
     * @return the lease, or empty
     */
    public Optional<Lease> lease() {
        return license().map(License::lease);
    }

    /**
     * Every product granted by a passing key.
     *
     * @return the product codes
     */
    public Set<String> products() {
        Set<String> products = new LinkedHashSet<>();
        licenses.forEach(l -> products.addAll(l.lease().products()));
        return products;
    }

    /**
     * Whether a passing key grants any of the products, such as {@code unlocks("all", "review")}.
     *
     * @param products product codes
     * @return true if one is granted
     */
    public boolean unlocks(String... products) {
        Set<String> granted = products();
        return Arrays.stream(products).anyMatch(granted::contains);
    }
}
