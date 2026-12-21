package io.github.kurkik.offlinelicenses;

import java.util.Optional;

/** The {@code last_result} of a lease file: what the server answered at the last renewal. */
public enum LastResult {
    /** {@code 200}, whether or not the new lease passed the check. */
    ISSUED("issued"),
    /** {@code 403}: the lease was deleted. */
    NO_ACCESS("no_access"),
    /** {@code 400}. */
    REJECTED("rejected"),
    /** Anything else: {@code 429}, {@code 5xx}, a timeout, no network. */
    UNAVAILABLE("unavailable");

    private final String code;

    LastResult(String code) {
        this.code = code;
    }

    /**
     * The value written to the file, such as {@code no_access}.
     *
     * @return the code
     */
    public String code() {
        return code;
    }

    /**
     * Finds a result by its code.
     *
     * @param code a code
     * @return the result, or empty if unknown
     */
    public static Optional<LastResult> fromCode(String code) {
        for (LastResult r : values()) {
            if (r.code.equals(code)) {
                return Optional.of(r);
            }
        }
        return Optional.empty();
    }

    /**
     * The result recorded for a server answer.
     *
     * @param response the answer
     * @return the result
     */
    public static LastResult of(LeaseResponse response) {
        if (response instanceof LeaseResponse.Issued) {
            return ISSUED;
        }
        if (response instanceof LeaseResponse.NoAccess) {
            return NO_ACCESS;
        }
        if (response instanceof LeaseResponse.Rejected) {
            return REJECTED;
        }
        return UNAVAILABLE;
    }

    @Override
    public String toString() {
        return code;
    }
}
