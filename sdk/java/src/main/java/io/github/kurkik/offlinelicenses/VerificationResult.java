package io.github.kurkik.offlinelicenses;

import java.util.Objects;
import java.util.Optional;

/** The outcome of {@link Verifier#verify}: {@link Valid} or {@link Invalid}. */
public sealed interface VerificationResult {

    /**
     * Whether the check passed.
     *
     * @return true for {@link Valid}
     */
    boolean valid();

    /**
     * The lease, if its signature verified and its claims could be read: present for every {@link Valid} result and
     * for {@link Invalid} results from {@link Reason#WRONG_ENVIRONMENT} on, so a product can say which key expired.
     *
     * @return the lease, or empty
     */
    Optional<Lease> leaseIfSigned();

    /**
     * The check passed.
     *
     * @param lease the verified lease
     */
    record Valid(Lease lease) implements VerificationResult {
        /**
         * Checks the argument.
         *
         * @param lease the verified lease
         */
        public Valid {
            Objects.requireNonNull(lease, "lease");
        }

        @Override
        public boolean valid() {
            return true;
        }

        @Override
        public Optional<Lease> leaseIfSigned() {
            return Optional.of(lease);
        }
    }

    /**
     * The check failed.
     *
     * @param reason the first step that failed
     * @param lease the lease if its signature verified and its claims were read (from
     *     {@link Reason#WRONG_ENVIRONMENT} on), else {@code null}
     */
    record Invalid(Reason reason, Lease lease) implements VerificationResult {
        /**
         * Checks the arguments.
         *
         * @param reason the first step that failed
         * @param lease the lease, or {@code null}
         */
        public Invalid {
            Objects.requireNonNull(reason, "reason");
        }

        /**
         * A failure with no readable lease.
         *
         * @param reason the first step that failed
         */
        public Invalid(Reason reason) {
            this(reason, null);
        }

        @Override
        public boolean valid() {
            return false;
        }

        @Override
        public Optional<Lease> leaseIfSigned() {
            return Optional.ofNullable(lease);
        }
    }
}
