package io.github.kurkik.offlinelicenses;

import java.util.Optional;

/**
 * Why an offline key or lease failed the check. The constants are in the order of the check: the first step that
 * fails gives the reason ({@code docs/validating.md}, "The check").
 */
public enum Reason {
    /**
     * Not three non-empty unpadded base64url parts; header or payload not a JSON object; or a claim of the wrong type.
     */
    MALFORMED("malformed"),
    /** The header's {@code alg} is not {@code EdDSA}. */
    UNSUPPORTED_ALGORITHM("unsupported_algorithm"),
    /** No {@code kid}, or one that is not among the trusted public keys. */
    UNKNOWN_KEY("unknown_key"),
    /** The signature does not verify, including a signature that is not 64 bytes. */
    BAD_SIGNATURE("bad_signature"),
    /** The claim {@code v} is not the number 1. */
    UNSUPPORTED_VERSION("unsupported_version"),
    /** The claim {@code env} differs from the configured environment. */
    WRONG_ENVIRONMENT("wrong_environment"),
    /** None of the lease's products is accepted. */
    NO_ACCEPTED_PRODUCT("no_accepted_product"),
    /** {@code iat} is later than now plus the clock skew. */
    ISSUED_IN_FUTURE("issued_in_future"),
    /** Now is earlier than the last time a check passed, minus the clock skew: the clock was set back. */
    CLOCK_SET_BACK("clock_set_back"),
    /** Now is at or after {@code exp}. */
    EXPIRED("expired");

    private final String code;

    Reason(String code) {
        this.code = code;
    }

    /**
     * The code every SDK uses, such as {@code no_accepted_product}.
     *
     * @return the code
     */
    public String code() {
        return code;
    }

    /**
     * Finds a reason by its code.
     *
     * @param code a code such as {@code expired}
     * @return the reason, or empty if the code is unknown
     */
    public static Optional<Reason> fromCode(String code) {
        for (Reason r : values()) {
            if (r.code.equals(code)) {
                return Optional.of(r);
            }
        }
        return Optional.empty();
    }

    /**
     * Whether a new lease for the same license key could fix this. False for {@link #CLOCK_SET_BACK},
     * {@link #ISSUED_IN_FUTURE} (the local clock is wrong) and {@link #NO_ACCEPTED_PRODUCT} (the key is for another
     * product).
     *
     * @return true if fetching a new lease may help
     */
    public boolean fixedByNewLease() {
        return this != CLOCK_SET_BACK && this != ISSUED_IN_FUTURE && this != NO_ACCEPTED_PRODUCT;
    }

    @Override
    public String toString() {
        return code;
    }
}
