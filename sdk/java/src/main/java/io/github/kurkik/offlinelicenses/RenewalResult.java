package io.github.kurkik.offlinelicenses;

import java.util.Optional;

/**
 * The outcome of one renewal of a license key's lease ({@link Licensing#renew}).
 *
 * @param response what the server answered
 * @param check the check of the issued lease, or {@code null} unless the answer was {@link LeaseResponse.Issued}
 * @param entry the lease file's content after the renewal
 */
public record RenewalResult(LeaseResponse response, VerificationResult check, CacheEntry entry) {

    /**
     * The new lease, if the server issued one that passed the check.
     *
     * @return the lease, or empty
     */
    public Optional<Lease> lease() {
        return check instanceof VerificationResult.Valid
                ? Optional.of(((VerificationResult.Valid) check).lease()) : Optional.empty();
    }
}
