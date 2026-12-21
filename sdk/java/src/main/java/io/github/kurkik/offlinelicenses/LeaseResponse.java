package io.github.kurkik.offlinelicenses;

import java.util.Objects;

/**
 * The server's answer to {@link LeaseClient#requestLease} ({@code docs/validating.md}, "What a product does with each
 * answer"). The lease in {@link Issued} has not been checked yet: run it through a {@link Verifier}.
 */
public sealed interface LeaseResponse {

    /**
     * {@code 200}: the key grants its product. Check the lease, then store it in place of the old one.
     *
     * @param lease the new lease, a compact JWS, not yet checked
     * @param expiresAt the server's {@code expires_at} (RFC 3339, for display), or {@code null} if absent
     */
    record Issued(String lease, String expiresAt) implements LeaseResponse {
        /**
         * Checks the arguments.
         *
         * @param lease the lease
         * @param expiresAt the expiry text, or {@code null}
         */
        public Issued {
            Objects.requireNonNull(lease, "lease");
        }

        @Override
        public String toString() {
            return "Issued[expiresAt=" + expiresAt + "]";
        }
    }

    /**
     * {@code 403}: the license key no longer grants the product (unknown, revoked, disabled, ended). Delete the cached
     * lease now. This is the only answer that takes a license away early.
     *
     * @param error the server's error code, normally {@code no_access}
     */
    record NoAccess(String error) implements LeaseResponse {
    }

    /**
     * {@code 400}: not a key this server knows ({@code unknown_prefix}, also a product that gets no offline keys when
     * {@code offline} is true) or a malformed request ({@code malformed}). Refuse the key; keep any cached lease.
     *
     * @param error the server's error code, or {@code null} if the body had none
     */
    record Rejected(String error) implements LeaseResponse {
    }

    /**
     * No usable answer: {@code 429}, {@code 5xx}, any other status, a {@code 200} without a lease, a timeout or no
     * network. Keep the cached lease and retry at the next renewal.
     *
     * @param status the HTTP status, or {@code 0} if no answer arrived
     * @param detail what happened, for logs: the server's error code, {@code timeout}, or the exception message
     */
    record Unavailable(int status, String detail) implements LeaseResponse {
    }
}
