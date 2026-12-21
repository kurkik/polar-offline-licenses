package io.github.kurkik.offlinelicenses;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A deployment of the server: where it runs, its environment, the key it signs with and the public keys products
 * trust. The deployments this repository runs are built in: {@link Deployments#get(String)}. Products running their
 * own deployment make their own.
 *
 * @param serverUrl where leases come from ({@code SERVER_URL}), or {@code null} if the deployment has none
 * @param env the environment name leases carry ({@code ENV})
 * @param kid the key id the server currently signs with
 * @param publicKeys trusted keys, {@code kid} to raw Ed25519 public key in base64url ({@code PUBLIC_KEYS}); may be
 *     empty for a deployment that has no key yet, whose leases are then all rejected with {@link Reason#UNKNOWN_KEY}
 */
public record Deployment(URI serverUrl, String env, String kid, Map<String, String> publicKeys) {

    /**
     * Checks and copies the arguments.
     *
     * @param serverUrl the server, or {@code null}
     * @param env the environment
     * @param kid the current key id
     * @param publicKeys the trusted keys
     */
    public Deployment {
        Objects.requireNonNull(env, "env");
        Objects.requireNonNull(kid, "kid");
        publicKeys = Collections.unmodifiableMap(new LinkedHashMap<>(publicKeys));
    }

    /**
     * Settings for a {@link Verifier} that accepts this deployment's leases for the given products.
     *
     * @param acceptedProducts the products the product accepts, such as {@code all}, {@code review}
     * @return the settings
     */
    public VerifierConfig verifierConfig(String... acceptedProducts) {
        return VerifierConfig.builder()
                .publicKeys(publicKeys)
                .environment(env)
                .acceptedProducts(acceptedProducts)
                .build();
    }
}
