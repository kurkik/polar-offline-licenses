package io.github.kurkik.offlinelicenses;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Settings of {@link Licensing} ({@code docs/validating.md}, "Parameters" and "Where keys come from"). Build one with
 * {@link #builder()}:
 *
 * <pre>{@code
 * LicensingConfig config = LicensingConfig.builder()
 *         .deployment(Deployments.get("sandbox"), "all", "review")   // verifier + server URL
 *         .namespace("review")
 *         .cacheDirectory(LeaseCache.defaultDirectory("kurkik", "KURKIK_CACHE"))
 *         .environmentPrefixes("KURKIK_REVIEW", "KURKIK")   // KURKIK_REVIEW_LICENSE_LEASE, …, KURKIK_LICENSE_KEY
 *         .keyPrefixes("KURKIK-ALL-", "KURKIK-REVIEW-")
 *         .build();
 * }</pre>
 *
 * @param verifier what the check accepts
 * @param serverUrl where leases come from ({@code SERVER_URL})
 * @param namespace the product's name in cache file names, such as {@code review}
 * @param cacheDirectory where lease files and the last-seen file live
 * @param leaseVariables source 1: environment variables holding an offline key, product-specific first
 * @param leaseFileVariables source 2: environment variables naming a file that holds an offline key
 * @param keyVariables source 3: environment variables holding a license key
 * @param keyPrefixes license key prefixes the product accepts; a key with another prefix is refused without asking
 *     the server. Empty: every key is sent to the server
 * @param renewInterval how often a license key's lease is renewed online ({@code RENEW_INTERVAL})
 * @param firstFetchTimeout how long a check waits when a license key has no usable lease ({@code FIRST_FETCH_TIMEOUT})
 * @param endingSoon an offline key closer than this to {@code exp} is "ending soon" ({@code ENDING_SOON})
 * @param requestTimeout timeout of background renewals and of {@link Licensing#set}
 */
public record LicensingConfig(
        VerifierConfig verifier,
        URI serverUrl,
        String namespace,
        Path cacheDirectory,
        List<String> leaseVariables,
        List<String> leaseFileVariables,
        List<String> keyVariables,
        List<String> keyPrefixes,
        Duration renewInterval,
        Duration firstFetchTimeout,
        Duration endingSoon,
        Duration requestTimeout) {

    /** The default {@code RENEW_INTERVAL}: 1 day. */
    public static final Duration DEFAULT_RENEW_INTERVAL = Duration.ofDays(1);
    /** The default {@code FIRST_FETCH_TIMEOUT}: 10 seconds. */
    public static final Duration DEFAULT_FIRST_FETCH_TIMEOUT = Duration.ofSeconds(10);
    /** The default {@code ENDING_SOON}: 3 days. */
    public static final Duration DEFAULT_ENDING_SOON = Duration.ofDays(3);
    /** The default request timeout: 30 seconds. */
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    /** How long a CLI should wait for a background renewal when it exits: 2 seconds. */
    public static final Duration DEFAULT_EXIT_WAIT = Duration.ofSeconds(2);

    /**
     * Checks and copies the settings.
     *
     * @param verifier the verifier settings
     * @param serverUrl the server
     * @param namespace the namespace
     * @param cacheDirectory the cache directory
     * @param leaseVariables source 1 variables
     * @param leaseFileVariables source 2 variables
     * @param keyVariables source 3 variables
     * @param keyPrefixes accepted prefixes
     * @param renewInterval the renewal interval
     * @param firstFetchTimeout the first fetch timeout
     * @param endingSoon the ending-soon period
     * @param requestTimeout the request timeout
     * @throws IllegalArgumentException if a setting is invalid
     */
    public LicensingConfig {
        Objects.requireNonNull(verifier, "verifier");
        Objects.requireNonNull(serverUrl, "serverUrl");
        LeaseCache.checkNamespace(namespace);
        Objects.requireNonNull(cacheDirectory, "cacheDirectory");
        leaseVariables = List.copyOf(leaseVariables);
        leaseFileVariables = List.copyOf(leaseFileVariables);
        keyVariables = List.copyOf(keyVariables);
        keyPrefixes = List.copyOf(keyPrefixes);
        positive(renewInterval, "renewInterval");
        positive(firstFetchTimeout, "firstFetchTimeout");
        Objects.requireNonNull(endingSoon, "endingSoon");
        positive(requestTimeout, "requestTimeout");
    }

    private static void positive(Duration d, String name) {
        Objects.requireNonNull(d, name);
        if (d.isNegative() || d.isZero()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }

    /**
     * Starts a builder. Durations default to the values in {@code docs/validating.md}; no environment variables are
     * read unless you name them.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /** Builds a {@link LicensingConfig}. */
    public static final class Builder {
        private VerifierConfig verifier;
        private URI serverUrl;
        private String namespace;
        private Path cacheDirectory;
        private final List<String> leaseVariables = new ArrayList<>();
        private final List<String> leaseFileVariables = new ArrayList<>();
        private final List<String> keyVariables = new ArrayList<>();
        private final List<String> keyPrefixes = new ArrayList<>();
        private Duration renewInterval = DEFAULT_RENEW_INTERVAL;
        private Duration firstFetchTimeout = DEFAULT_FIRST_FETCH_TIMEOUT;
        private Duration endingSoon = DEFAULT_ENDING_SOON;
        private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;

        private Builder() {
        }

        /**
         * Sets what the check accepts.
         *
         * @param verifier the verifier settings
         * @return this builder
         */
        public Builder verifier(VerifierConfig verifier) {
            this.verifier = verifier;
            return this;
        }

        /**
         * Uses a deployment: its server URL and a verifier that accepts its leases for the given products.
         *
         * @param deployment such as {@link Deployments#get(String) Deployments.get("production")}
         * @param acceptedProducts the products the product accepts
         * @return this builder
         * @throws IllegalArgumentException if the deployment has no server URL
         */
        public Builder deployment(Deployment deployment, String... acceptedProducts) {
            if (deployment.serverUrl() == null) {
                throw new IllegalArgumentException("the deployment has no server URL");
            }
            this.serverUrl = deployment.serverUrl();
            this.verifier = deployment.verifierConfig(acceptedProducts);
            return this;
        }

        /**
         * Sets the server.
         *
         * @param serverUrl such as {@code https://license.example.com}
         * @return this builder
         */
        public Builder serverUrl(URI serverUrl) {
            this.serverUrl = serverUrl;
            return this;
        }

        /**
         * Sets the namespace in cache file names.
         *
         * @param namespace such as {@code review}
         * @return this builder
         */
        public Builder namespace(String namespace) {
            this.namespace = namespace;
            return this;
        }

        /**
         * Sets the cache directory.
         *
         * @param cacheDirectory such as {@link LeaseCache#defaultDirectory(String, String)}
         * @return this builder
         */
        public Builder cacheDirectory(Path cacheDirectory) {
            this.cacheDirectory = cacheDirectory;
            return this;
        }

        /**
         * Adds environment variables for every source from name prefixes, product-specific first: for each prefix
         * {@code P}, {@code P_LICENSE_LEASE}, {@code P_LICENSE_LEASE_FILE} and {@code P_LICENSE_KEY}.
         *
         * @param prefixes such as {@code KURKIK_REVIEW}, {@code KURKIK}
         * @return this builder
         */
        public Builder environmentPrefixes(String... prefixes) {
            for (String p : prefixes) {
                leaseVariables.add(p + "_LICENSE_LEASE");
                leaseFileVariables.add(p + "_LICENSE_LEASE_FILE");
                keyVariables.add(p + "_LICENSE_KEY");
            }
            return this;
        }

        /**
         * Adds source 1 variables (an offline key in the variable).
         *
         * @param names variable names, product-specific first
         * @return this builder
         */
        public Builder leaseVariables(String... names) {
            leaseVariables.addAll(Arrays.asList(names));
            return this;
        }

        /**
         * Adds source 2 variables (a file holding an offline key).
         *
         * @param names variable names, product-specific first
         * @return this builder
         */
        public Builder leaseFileVariables(String... names) {
            leaseFileVariables.addAll(Arrays.asList(names));
            return this;
        }

        /**
         * Adds source 3 variables (a license key).
         *
         * @param names variable names, product-specific first
         * @return this builder
         */
        public Builder keyVariables(String... names) {
            keyVariables.addAll(Arrays.asList(names));
            return this;
        }

        /**
         * Adds accepted license key prefixes (case-sensitive), such as {@code KURKIK-REVIEW-}.
         *
         * @param prefixes the prefixes
         * @return this builder
         */
        public Builder keyPrefixes(String... prefixes) {
            keyPrefixes.addAll(Arrays.asList(prefixes));
            return this;
        }

        /**
         * Sets {@code RENEW_INTERVAL}.
         *
         * @param renewInterval the interval
         * @return this builder
         */
        public Builder renewInterval(Duration renewInterval) {
            this.renewInterval = renewInterval;
            return this;
        }

        /**
         * Sets {@code FIRST_FETCH_TIMEOUT}.
         *
         * @param firstFetchTimeout the timeout
         * @return this builder
         */
        public Builder firstFetchTimeout(Duration firstFetchTimeout) {
            this.firstFetchTimeout = firstFetchTimeout;
            return this;
        }

        /**
         * Sets {@code ENDING_SOON}.
         *
         * @param endingSoon the period
         * @return this builder
         */
        public Builder endingSoon(Duration endingSoon) {
            this.endingSoon = endingSoon;
            return this;
        }

        /**
         * Sets the timeout of background renewals and of {@link Licensing#set}.
         *
         * @param requestTimeout the timeout
         * @return this builder
         */
        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
            return this;
        }

        /**
         * Builds the settings.
         *
         * @return the settings
         * @throws IllegalArgumentException if a setting is missing or invalid
         * @throws NullPointerException if a required setting is missing
         */
        public LicensingConfig build() {
            return new LicensingConfig(verifier, serverUrl, namespace, cacheDirectory, leaseVariables,
                    leaseFileVariables, keyVariables, keyPrefixes, renewInterval, firstFetchTimeout, endingSoon,
                    requestTimeout);
        }
    }
}
