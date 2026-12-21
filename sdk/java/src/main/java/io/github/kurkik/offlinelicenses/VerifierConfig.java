package io.github.kurkik.offlinelicenses;

import io.github.kurkik.offlinelicenses.internal.Text;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What the check accepts ({@code docs/validating.md}, "Parameters"). Build one with {@link #builder()}:
 *
 * <pre>{@code
 * VerifierConfig config = VerifierConfig.builder()
 *         .publicKey("acme-2027-01", "<raw Ed25519 public key, base64url>")
 *         .environment("production")
 *         .acceptedProducts("all", "review")
 *         .build();
 * }</pre>
 *
 * <p>For the deployments built into the SDK, use {@link Deployment#verifierConfig(String...)}.
 *
 * @param publicKeys trusted signing keys: {@code kid} to the raw 32-byte Ed25519 public key in unpadded base64url
 *     ({@code PUBLIC_KEYS}); ship the current and the next key so the server can rotate. May be empty (a
 *     deployment with no key yet): every lease is then rejected with {@link Reason#UNKNOWN_KEY}
 * @param environment the only {@code env} accepted ({@code ENV}), such as {@code production} or {@code sandbox}
 * @param acceptedProducts a lease must name at least one of these ({@code ACCEPTED_PRODUCTS})
 * @param clockSkew tolerance for {@code iat} in the future and for the clock-rollback check ({@code CLOCK_SKEW})
 */
public record VerifierConfig(
        Map<String, String> publicKeys, String environment, Set<String> acceptedProducts, Duration clockSkew) {

    /** The default {@code CLOCK_SKEW}: 5 minutes. */
    public static final Duration DEFAULT_CLOCK_SKEW = Duration.ofMinutes(5);

    /**
     * Checks and copies the settings.
     *
     * @param publicKeys trusted keys, each 32 bytes in base64url; may be empty
     * @param environment the accepted environment
     * @param acceptedProducts accepted products, at least one
     * @param clockSkew not negative
     * @throws IllegalArgumentException if a setting is invalid
     */
    public VerifierConfig {
        Objects.requireNonNull(environment, "environment");
        Objects.requireNonNull(clockSkew, "clockSkew");
        publicKeys.forEach((kid, key) -> {
            Objects.requireNonNull(kid, "kid");
            if (key == null || !Text.isBase64Url(key) || Text.base64Url(key).length != 32) {
                throw new IllegalArgumentException(
                        "public key " + kid + " is not a raw 32-byte Ed25519 key in unpadded base64url");
            }
        });
        publicKeys = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(publicKeys));
        if (acceptedProducts.isEmpty()) {
            throw new IllegalArgumentException("at least one accepted product is required");
        }
        acceptedProducts = java.util.Collections.unmodifiableSet(new LinkedHashSet<>(acceptedProducts));
        if (clockSkew.isNegative()) {
            throw new IllegalArgumentException("clockSkew must not be negative");
        }
    }

    /**
     * Starts a builder. {@code clockSkew} defaults to {@link #DEFAULT_CLOCK_SKEW}.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Parses public keys written as {@code kid:key} pairs separated by commas, the form of {@code POL_IT_PUBLIC_KEYS}:
     * {@code acme-2027-01:<key>,acme-2027-07:<key>}.
     *
     * @param spec the pairs
     * @return {@code kid} to key, in the given order
     * @throws IllegalArgumentException if a pair has no {@code :}
     */
    public static Map<String, String> parsePublicKeys(String spec) {
        Map<String, String> keys = new LinkedHashMap<>();
        for (String pair : spec.split(",")) {
            String p = pair.trim();
            if (p.isEmpty()) {
                continue;
            }
            int colon = p.lastIndexOf(':');
            if (colon <= 0) {
                throw new IllegalArgumentException("expected kid:key, got " + p);
            }
            keys.put(p.substring(0, colon).trim(), p.substring(colon + 1).trim());
        }
        return keys;
    }

    /** Builds a {@link VerifierConfig}. */
    public static final class Builder {
        private final Map<String, String> publicKeys = new LinkedHashMap<>();
        private String environment;
        private final Set<String> acceptedProducts = new LinkedHashSet<>();
        private Duration clockSkew = DEFAULT_CLOCK_SKEW;

        private Builder() {
        }

        /**
         * Trusts a signing key.
         *
         * @param kid the key id in the lease header
         * @param rawBase64Url the raw 32-byte Ed25519 public key, unpadded base64url (the JWK {@code x})
         * @return this builder
         */
        public Builder publicKey(String kid, String rawBase64Url) {
            publicKeys.put(Objects.requireNonNull(kid, "kid"), Objects.requireNonNull(rawBase64Url, "key"));
            return this;
        }

        /**
         * Trusts several signing keys.
         *
         * @param keys {@code kid} to raw base64url key
         * @return this builder
         */
        public Builder publicKeys(Map<String, String> keys) {
            keys.forEach(this::publicKey);
            return this;
        }

        /**
         * Sets the accepted environment.
         *
         * @param environment such as {@code production}
         * @return this builder
         */
        public Builder environment(String environment) {
            this.environment = Objects.requireNonNull(environment, "environment");
            return this;
        }

        /**
         * Adds accepted products.
         *
         * @param products product codes
         * @return this builder
         */
        public Builder acceptedProducts(String... products) {
            return acceptedProducts(Arrays.asList(products));
        }

        /**
         * Adds accepted products.
         *
         * @param products product codes
         * @return this builder
         */
        public Builder acceptedProducts(Collection<String> products) {
            products.forEach(p -> acceptedProducts.add(Objects.requireNonNull(p, "product")));
            return this;
        }

        /**
         * Sets {@code CLOCK_SKEW}.
         *
         * @param clockSkew the tolerance
         * @return this builder
         */
        public Builder clockSkew(Duration clockSkew) {
            this.clockSkew = Objects.requireNonNull(clockSkew, "clockSkew");
            return this;
        }

        /**
         * Builds the settings.
         *
         * @return the settings
         * @throws IllegalArgumentException if a setting is missing or invalid
         */
        public VerifierConfig build() {
            if (environment == null) {
                throw new IllegalArgumentException("environment is required");
            }
            return new VerifierConfig(publicKeys, environment, acceptedProducts, clockSkew);
        }
    }
}
