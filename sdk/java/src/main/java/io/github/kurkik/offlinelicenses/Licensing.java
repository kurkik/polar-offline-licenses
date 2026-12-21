package io.github.kurkik.offlinelicenses;

import io.github.kurkik.offlinelicenses.internal.Text;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Finds a product's keys, keeps the leases of license keys cached and renewed, and records when a check last passed
 * ({@code docs/validating.md}). Thread-safe; make one per product and reuse it.
 *
 * <p>Sources are checked in order: offline keys in {@link LicensingConfig#leaseVariables() variables}, offline keys in
 * {@link LicensingConfig#leaseFileVariables() files}, license keys in {@link LicensingConfig#keyVariables()
 * variables}, then the {@link KeyStore}. A key that fails is skipped (and reported) and the next source is tried.
 *
 * <p>Network use: a license key with a valid cached lease never waits on the network; its lease is renewed in the
 * background at most once per {@link LicensingConfig#renewInterval() RENEW_INTERVAL}, the attempt recorded before the
 * request. A license key with no usable lease is fetched before the check returns, waiting at most
 * {@link LicensingConfig#firstFetchTimeout() FIRST_FETCH_TIMEOUT}. Only a {@code 403} deletes a cached lease.
 *
 * <pre>{@code
 * try (Licensing licensing = Licensing.builder(config).keyStore(keychain).build()) {
 *     LicenseStatus status = licensing.check();
 *     if (!status.unlocks("all", "review")) { ... refuse ... }
 *     status.lease().ifPresent(l -> System.err.println(HolderLine.format(l, "Kurkik Review", ZoneId.systemDefault())));
 *     ... run the command ...
 *     licensing.awaitIdle(LicensingConfig.DEFAULT_EXIT_WAIT);
 * }
 * }</pre>
 */
public final class Licensing implements AutoCloseable {
    private final LicensingConfig config;
    private final Verifier verifier;
    private final LeaseClient client;
    private final LeaseCache cache;
    private final LastSeen lastSeen;
    private final KeyStore keyStore;
    private final Function<String, String> environment;
    private final Clock clock;
    private final Executor executor;
    private final ExecutorService ownedExecutor;
    private final Map<String, CompletableFuture<RenewalResult>> inFlight = new ConcurrentHashMap<>();

    private Licensing(Builder b) {
        this.config = b.config;
        this.verifier = new Verifier(config.verifier());
        this.client = b.client != null ? b.client
                : new LeaseClient(config.serverUrl(), b.transport != null ? b.transport : HttpTransport.jdk(),
                        config.requestTimeout());
        this.cache = new LeaseCache(config.cacheDirectory(), config.namespace());
        this.lastSeen = b.lastSeen != null ? b.lastSeen : new LastSeen(config.cacheDirectory(), config.namespace());
        this.keyStore = b.keyStore;
        this.environment = b.environment;
        this.clock = b.clock;
        if (b.executor != null) {
            this.executor = b.executor;
            this.ownedExecutor = null;
        } else {
            this.ownedExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "polar-offline-licenses-renewal");
                t.setDaemon(true);
                return t;
            });
            this.executor = ownedExecutor;
        }
    }

    /**
     * Starts a builder.
     *
     * @param config the settings
     * @return a new builder
     */
    public static Builder builder(LicensingConfig config) {
        return new Builder(config);
    }

    /** Builds a {@link Licensing}. Only the settings are required. */
    public static final class Builder {
        private final LicensingConfig config;
        private KeyStore keyStore = new InMemoryKeyStore();
        private Function<String, String> environment = System::getenv;
        private Clock clock = Clock.systemUTC();
        private Executor executor;
        private HttpTransport transport;
        private LeaseClient client;
        private LastSeen lastSeen;

        private Builder(LicensingConfig config) {
            this.config = Objects.requireNonNull(config, "config");
        }

        /**
         * Sets where keys from {@code licence set} are kept. Default: an empty {@link InMemoryKeyStore}.
         *
         * @param keyStore the store
         * @return this builder
         */
        public Builder keyStore(KeyStore keyStore) {
            this.keyStore = Objects.requireNonNull(keyStore, "keyStore");
            return this;
        }

        /**
         * Sets how environment variables are read. Default: {@link System#getenv(String)}.
         *
         * @param environment variable name to value, or {@code null} if unset
         * @return this builder
         */
        public Builder environment(Function<String, String> environment) {
            this.environment = Objects.requireNonNull(environment, "environment");
            return this;
        }

        /**
         * Sets the clock. Default: {@link Clock#systemUTC()}.
         *
         * @param clock the clock
         * @return this builder
         */
        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        /**
         * Sets where background renewals run. Default: one daemon thread owned by the {@link Licensing}, stopped by
         * {@link Licensing#close()}. An executor you give is never shut down by the SDK.
         *
         * @param executor the executor
         * @return this builder
         */
        public Builder executor(Executor executor) {
            this.executor = Objects.requireNonNull(executor, "executor");
            return this;
        }

        /**
         * Sets the HTTP transport of the default {@link LeaseClient}. Default: {@link HttpTransport#jdk()}.
         *
         * @param transport the transport
         * @return this builder
         */
        public Builder transport(HttpTransport transport) {
            this.transport = Objects.requireNonNull(transport, "transport");
            return this;
        }

        /**
         * Sets the client, instead of one built from {@link LicensingConfig#serverUrl()}.
         *
         * @param client the client
         * @return this builder
         */
        public Builder client(LeaseClient client) {
            this.client = Objects.requireNonNull(client, "client");
            return this;
        }

        /**
         * Keeps the last-seen record somewhere other than {@code <cacheDirectory>/last-seen-<namespace>} (an IDE
         * plugin keeps it in its settings, for example).
         *
         * @param lastSeen the record
         * @return this builder
         */
        public Builder lastSeen(LastSeen lastSeen) {
            this.lastSeen = Objects.requireNonNull(lastSeen, "lastSeen");
            return this;
        }

        /**
         * Builds it.
         *
         * @return the licensing
         */
        public Licensing build() {
            return new Licensing(this);
        }
    }

    // ------------------------------------------------------------------------------------------------- accessors

    /**
     * The settings.
     *
     * @return the settings
     */
    public LicensingConfig config() {
        return config;
    }

    /**
     * The verifier built from the settings.
     *
     * @return the verifier
     */
    public Verifier verifier() {
        return verifier;
    }

    /**
     * The client used for renewals.
     *
     * @return the client
     */
    public LeaseClient client() {
        return client;
    }

    /**
     * The lease cache.
     *
     * @return the cache
     */
    public LeaseCache cache() {
        return cache;
    }

    /**
     * The last-seen record.
     *
     * @return the record
     */
    public LastSeen lastSeen() {
        return lastSeen;
    }

    /**
     * The key store.
     *
     * @return the store
     */
    public KeyStore keyStore() {
        return keyStore;
    }

    // ----------------------------------------------------------------------------------------------------- check

    private enum Mode {
        /** Stop at the first passing source; fetch and renew. */
        FIRST,
        /** Every source; fetch and renew. */
        ALL,
        /** Every source; no network, nothing written. */
        STATUS
    }

    /**
     * Runs the check for a licensed operation: tries the sources in order and stops at the first key that passes.
     * Records last-seen when a key passes, starts a background renewal when a license key's lease is due, and waits
     * up to {@code FIRST_FETCH_TIMEOUT} for a license key that has no usable lease.
     *
     * @return the outcome; never throws
     */
    public LicenseStatus check() {
        return evaluate(Mode.FIRST);
    }

    /**
     * Like {@link #check()}, but tries every source, for products with several keys (an IDE plugin whose keys grant
     * different products). {@link LicenseStatus#products()} is then the union.
     *
     * @return the outcome; never throws
     */
    public LicenseStatus checkAll() {
        return evaluate(Mode.ALL);
    }

    /**
     * What every source holds now, for {@code licence status}: no network, no renewal, nothing written.
     *
     * @return the outcome; never throws
     */
    public LicenseStatus status() {
        return evaluate(Mode.STATUS);
    }

    private LicenseStatus evaluate(Mode mode) {
        Instant now = clock.instant();
        Instant seen = lastSeen.read().orElse(null);
        List<LicenseStatus.License> licenses = new ArrayList<>();
        List<LicenseStatus.Skipped> skipped = new ArrayList<>();
        boolean stop = mode == Mode.FIRST;

        sources:
        {
            for (String name : config.leaseVariables()) {
                String value = environment.apply(name);
                if (Text.isBlank(value)) {
                    continue;
                }
                offlineKey(new Source(Source.Kind.LEASE_VARIABLE, name, true, null), value, now, seen, licenses, skipped);
                if (stop && !licenses.isEmpty()) {
                    break sources;
                }
            }
            for (String name : config.leaseFileVariables()) {
                String value = environment.apply(name);
                if (Text.isBlank(value)) {
                    continue;
                }
                Path path = Paths.get(Text.trim(value));
                Source source = new Source(Source.Kind.LEASE_FILE, name, true, path);
                String token;
                try {
                    token = Files.readString(path, StandardCharsets.UTF_8);
                } catch (IOException | RuntimeException e) {
                    skipped.add(new LicenseStatus.Skipped(source, "cannot read " + path + ": " + e.getMessage(),
                            null, null, null));
                    continue;
                }
                offlineKey(source, token, now, seen, licenses, skipped);
                if (stop && !licenses.isEmpty()) {
                    break sources;
                }
            }
            for (String name : config.keyVariables()) {
                String value = environment.apply(name);
                if (Text.isBlank(value)) {
                    continue;
                }
                licenseKey(Source.Kind.KEY_VARIABLE, name, value, mode, now, seen, licenses, skipped);
                if (stop && !licenses.isEmpty()) {
                    break sources;
                }
            }
            List<String> stored;
            try {
                stored = keyStore.keys();
            } catch (IOException | RuntimeException e) {
                skipped.add(new LicenseStatus.Skipped(new Source(Source.Kind.KEY_STORE, "key store", false, null),
                        "cannot read the key store: " + e.getMessage(), null, null, null));
                stored = List.of();
            }
            for (String key : stored) {
                if (Text.isBlank(key)) {
                    continue;
                }
                if (Verifier.isOfflineKey(key)) {
                    offlineKey(new Source(Source.Kind.KEY_STORE, "key store", true, null), key, now, seen, licenses,
                            skipped);
                } else {
                    licenseKey(Source.Kind.KEY_STORE, "key store", key, mode, now, seen, licenses, skipped);
                }
                if (stop && !licenses.isEmpty()) {
                    break sources;
                }
            }
        }

        if (!licenses.isEmpty() && mode != Mode.STATUS) {
            try {
                lastSeen.record(now);
            } catch (IOException | RuntimeException e) {
                // Not fatal: the check passed; the record is written at the next check.
            }
        }
        return new LicenseStatus(now, licenses, skipped);
    }

    private void offlineKey(Source source, String token, Instant now, Instant seen,
            List<LicenseStatus.License> licenses, List<LicenseStatus.Skipped> skipped) {
        VerificationResult r = verifier.verify(token, now, seen);
        if (r instanceof VerificationResult.Valid) {
            Lease lease = ((VerificationResult.Valid) r).lease();
            licenses.add(new LicenseStatus.License(source, lease, lease.endsWithin(now, config.endingSoon())));
        } else {
            VerificationResult.Invalid invalid = (VerificationResult.Invalid) r;
            skipped.add(new LicenseStatus.Skipped(source, describe(invalid), invalid.reason(), invalid.lease(), null));
        }
    }

    private static String describe(VerificationResult.Invalid invalid) {
        if (invalid.reason() == Reason.EXPIRED && invalid.lease() != null) {
            return "expired on " + invalid.lease().expiresAt();
        }
        return "failed the check: " + invalid.reason().code();
    }

    private boolean prefixAccepted(String key) {
        return config.keyPrefixes().isEmpty() || config.keyPrefixes().stream().anyMatch(key::startsWith);
    }

    private void licenseKey(Source.Kind kind, String name, String rawKey, Mode mode, Instant now, Instant seen,
            List<LicenseStatus.License> licenses, List<LicenseStatus.Skipped> skipped) {
        String key = Text.trim(rawKey);
        Source source = new Source(kind, name, false, cache.file(key));
        if (!prefixAccepted(key)) {
            skipped.add(new LicenseStatus.Skipped(source, "the license key's prefix is not accepted", null, null, null));
            return;
        }
        CacheEntry entry = cache.read(key).orElse(null);
        VerificationResult cached = entry != null && entry.lease() != null ? verifier.verify(entry.lease(), now, seen) : null;
        if (cached instanceof VerificationResult.Valid) {
            if (mode != Mode.STATUS && renewalDue(entry, now)) {
                startRenewal(key);
            }
            licenses.add(new LicenseStatus.License(source, ((VerificationResult.Valid) cached).lease(), false));
            return;
        }
        VerificationResult.Invalid invalid = (VerificationResult.Invalid) cached;
        LastResult last = entry == null ? null : entry.lastResult();
        if (mode == Mode.STATUS || (invalid != null && !invalid.reason().fixedByNewLease())) {
            skipped.add(skippedLicenseKey(source, invalid, last));
            return;
        }
        if (!fetchAllowed(entry, now)) {
            skipped.add(new LicenseStatus.Skipped(source,
                    "the server refused this key (" + last.code() + ") at " + entry.renewalAttempted()
                            + "; asking again after the renewal interval",
                    invalid == null ? null : invalid.reason(), invalid == null ? null : invalid.lease(), last));
            return;
        }
        RenewalResult result = fetchNow(key);
        if (result.check() instanceof VerificationResult.Valid) {
            licenses.add(new LicenseStatus.License(source, ((VerificationResult.Valid) result.check()).lease(), false));
            return;
        }
        VerificationResult.Invalid now2 = result.check() instanceof VerificationResult.Invalid
                ? (VerificationResult.Invalid) result.check() : invalid;
        skipped.add(new LicenseStatus.Skipped(source, "no usable lease; the server answered " + answer(result.response()),
                now2 == null ? null : now2.reason(), now2 == null ? null : now2.lease(), result.entry().lastResult()));
    }

    private static LicenseStatus.Skipped skippedLicenseKey(Source source, VerificationResult.Invalid invalid,
            LastResult last) {
        if (invalid == null) {
            return new LicenseStatus.Skipped(source,
                    "no cached lease" + (last != null ? "; the server answered " + last.code() + " last" : ""),
                    null, null, last);
        }
        return new LicenseStatus.Skipped(source, "cached lease " + describe(invalid), invalid.reason(), invalid.lease(),
                last);
    }

    private static String answer(LeaseResponse response) {
        if (response instanceof LeaseResponse.Issued) {
            return "200, but the lease failed the check";
        }
        if (response instanceof LeaseResponse.NoAccess) {
            return "403 " + ((LeaseResponse.NoAccess) response).error();
        }
        if (response instanceof LeaseResponse.Rejected) {
            return "400 " + ((LeaseResponse.Rejected) response).error();
        }
        LeaseResponse.Unavailable u = (LeaseResponse.Unavailable) response;
        return u.status() == 0 ? u.detail() : u.status() + " " + u.detail();
    }

    private boolean renewalDue(CacheEntry entry, Instant now) {
        return now.getEpochSecond() - entry.renewalAttemptedAt() >= config.renewInterval().getSeconds();
    }

    /**
     * A key with no usable lease is fetched now, unless the server refused it ({@code 403}, {@code 400}) within the
     * renewal interval: asking again on every run can't change the answer and would hit the rate limit.
     */
    private boolean fetchAllowed(CacheEntry entry, Instant now) {
        if (entry == null || entry.lastResult() == null) {
            return true;
        }
        if (entry.lastResult() == LastResult.NO_ACCESS || entry.lastResult() == LastResult.REJECTED) {
            return renewalDue(entry, now);
        }
        return true;
    }

    // --------------------------------------------------------------------------------------------------- renewal

    private RenewalResult fetchNow(String key) {
        Duration wait = config.firstFetchTimeout();
        CompletableFuture<RenewalResult> mine = new CompletableFuture<>();
        CompletableFuture<RenewalResult> running = inFlight.putIfAbsent(key, mine);
        if (running != null) {
            try {
                return running.get(wait.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                return new RenewalResult(new LeaseResponse.Unavailable(0, "timeout"), null,
                        cache.read(key).orElse(CacheEntry.EMPTY));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new RenewalResult(new LeaseResponse.Unavailable(0, "interrupted"), null,
                        cache.read(key).orElse(CacheEntry.EMPTY));
            } catch (ExecutionException e) {
                return new RenewalResult(new LeaseResponse.Unavailable(0, String.valueOf(e.getCause())), null,
                        cache.read(key).orElse(CacheEntry.EMPTY));
            }
        }
        try {
            RenewalResult result = renewNow(key, wait);
            mine.complete(result);
            return result;
        } catch (RuntimeException | Error e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, mine);
        }
    }

    private void startRenewal(String key) {
        CompletableFuture<RenewalResult> mine = new CompletableFuture<>();
        if (inFlight.putIfAbsent(key, mine) != null) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    CacheEntry entry = cache.read(key).orElse(CacheEntry.EMPTY);
                    // Another process may have renewed since the check read the file.
                    mine.complete(renewalDue(entry, clock.instant()) ? renewNow(key, config.requestTimeout()) : null);
                } catch (Throwable t) {
                    mine.completeExceptionally(t);
                } finally {
                    inFlight.remove(key, mine);
                }
            });
        } catch (RejectedExecutionException e) {
            inFlight.remove(key, mine);
            mine.complete(null);
        }
    }

    /**
     * Renews a license key's lease now, on the calling thread, whether or not it is due: records the attempt, asks
     * the server, checks a new lease and updates the lease file ({@code docs/validating.md}, "What the SDK does with
     * them"). The key does not have to be in the key store.
     *
     * @param licenseKey the license key
     * @return what happened; never throws for network or server problems
     */
    public RenewalResult renew(String licenseKey) {
        return renewNow(Text.trim(licenseKey), config.requestTimeout());
    }

    private RenewalResult renewNow(String key, Duration timeout) {
        Instant attempted = clock.instant();
        CacheEntry before = cache.read(key).orElse(CacheEntry.EMPTY).withRenewalAttemptedAt(attempted);
        writeQuietly(key, before);
        LeaseResponse response = client.requestLease(key, false, timeout);
        VerificationResult check = null;
        CacheEntry after;
        if (response instanceof LeaseResponse.Issued) {
            String lease = ((LeaseResponse.Issued) response).lease();
            check = verifier.verify(lease, clock.instant(), lastSeen.read().orElse(null));
            after = new CacheEntry(check.valid() ? Text.trim(lease) : before.lease(), before.renewalAttemptedAt(),
                    LastResult.ISSUED);
        } else if (response instanceof LeaseResponse.NoAccess) {
            after = new CacheEntry(null, before.renewalAttemptedAt(), LastResult.NO_ACCESS);
        } else {
            after = new CacheEntry(before.lease(), before.renewalAttemptedAt(), LastResult.of(response));
        }
        writeQuietly(key, after);
        return new RenewalResult(response, check, after);
    }

    private void writeQuietly(String key, CacheEntry entry) {
        try {
            cache.write(key, entry);
        } catch (IOException | RuntimeException e) {
            // Not fatal: the lease still works in this run; the next run renews again.
        }
    }

    /**
     * Waits until no renewal is running, for example for up to {@link LicensingConfig#DEFAULT_EXIT_WAIT} before a
     * CLI exits.
     *
     * @param timeout the longest wait
     * @return true if idle, false if a renewal was still running at the timeout
     */
    public boolean awaitIdle(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            List<CompletableFuture<RenewalResult>> running = new ArrayList<>(inFlight.values());
            if (running.isEmpty()) {
                return true;
            }
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return false;
            }
            try {
                CompletableFuture.allOf(running.toArray(new CompletableFuture<?>[0])).get(left, TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException e) {
                // A failed renewal is finished too; look again for renewals started meanwhile.
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ set, clear

    /**
     * Stores a key the user gave the product ({@code licence set}), either kind. An offline key is checked and stored
     * only if it passes; no request is made. A license key is refused without a request if its prefix isn't accepted;
     * otherwise a lease is requested now and the key is stored only if the server issues a lease that passes the
     * check, or if the server can't be reached (the lease is then fetched at the next check). A {@code 403} deletes the
     * key's cached lease.
     *
     * @param key a license key or offline key; surrounding whitespace is removed
     * @return what happened
     * @throws IOException if the key store can't be written
     */
    public SetResult set(String key) throws IOException {
        String k = Text.trim(Objects.requireNonNull(key, "key"));
        Instant now = clock.instant();
        if (Verifier.isOfflineKey(k)) {
            VerificationResult r = verifier.verify(k, now, lastSeen.read().orElse(null));
            if (r instanceof VerificationResult.Invalid) {
                return new SetResult.Invalid(((VerificationResult.Invalid) r).reason(),
                        ((VerificationResult.Invalid) r).lease());
            }
            keyStore.save(k);
            return new SetResult.Stored(((VerificationResult.Valid) r).lease(), true);
        }
        if (k.isEmpty() || !prefixAccepted(k)) {
            return new SetResult.Rejected("unknown_prefix");
        }
        LeaseResponse response = client.requestLease(k, false, config.requestTimeout());
        CacheEntry previous = cache.read(k).orElse(CacheEntry.EMPTY);
        if (response instanceof LeaseResponse.Issued) {
            String lease = Text.trim(((LeaseResponse.Issued) response).lease());
            VerificationResult r = verifier.verify(lease, clock.instant(), lastSeen.read().orElse(null));
            if (r instanceof VerificationResult.Invalid) {
                return new SetResult.Invalid(((VerificationResult.Invalid) r).reason(),
                        ((VerificationResult.Invalid) r).lease());
            }
            keyStore.save(k);
            writeQuietly(k, new CacheEntry(lease, now.getEpochSecond(), LastResult.ISSUED));
            return new SetResult.Stored(((VerificationResult.Valid) r).lease(), false);
        }
        if (response instanceof LeaseResponse.NoAccess) {
            cache.delete(k);
            return new SetResult.NoAccess(((LeaseResponse.NoAccess) response).error());
        }
        if (response instanceof LeaseResponse.Rejected) {
            return new SetResult.Rejected(((LeaseResponse.Rejected) response).error());
        }
        keyStore.save(k);
        writeQuietly(k, new CacheEntry(previous.lease(), now.getEpochSecond(), LastResult.UNAVAILABLE));
        return new SetResult.StoredWithoutLease((LeaseResponse.Unavailable) response);
    }

    /**
     * Removes a key from the key store and deletes its cached lease ({@code licence clear}).
     *
     * @param key the key; surrounding whitespace is removed
     * @throws IOException if the store or the cache can't be written
     */
    public void clear(String key) throws IOException {
        String k = Text.trim(Objects.requireNonNull(key, "key"));
        keyStore.delete(k);
        if (!Verifier.isOfflineKey(k)) {
            cache.delete(k);
        }
    }

    // -------------------------------------------------------------------------------------------------- describe

    /**
     * The lease file of a license key, whether or not it exists.
     *
     * @param licenseKey the key
     * @return the path
     */
    public Path cacheFile(String licenseKey) {
        return cache.file(licenseKey);
    }

    /**
     * What the cache holds for a license key, checked now, for {@code licence status}. No network.
     *
     * @param licenseKey the key
     * @return the description
     */
    public CacheDescription describe(String licenseKey) {
        CacheEntry entry = cache.read(licenseKey).orElse(null);
        VerificationResult check = entry != null && entry.lease() != null
                ? verifier.verify(entry.lease(), clock.instant(), lastSeen.read().orElse(null)) : null;
        return new CacheDescription(cache.file(licenseKey), entry, check);
    }

    /**
     * Stops the default renewal thread, if this instance made it. Does not wait: call {@link #awaitIdle} first to
     * let a renewal finish. An executor given to the builder is left alone.
     */
    @Override
    public void close() {
        if (ownedExecutor != null) {
            ownedExecutor.shutdown();
        }
    }

    @Override
    public String toString() {
        return "Licensing[" + config.namespace() + ", " + config.serverUrl() + "]";
    }
}
