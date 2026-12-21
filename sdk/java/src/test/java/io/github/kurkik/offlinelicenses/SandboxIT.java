package io.github.kurkik.offlinelicenses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;

/**
 * Integration tests against a deployed sandbox server (sdk/TESTING.md). Each test is skipped when its
 * {@code POL_IT_KEY_*} variable is unset. The whole suite makes 11 requests (the server allows 20 a minute).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SandboxIT {
    /** Defaults: the SDK's built-in sandbox deployment (from licensing.config.json); POL_IT_* override it. */
    static final Deployment SANDBOX = Deployments.get("sandbox");
    static final URI SERVER = System.getenv("POL_IT_SERVER_URL") == null || System.getenv("POL_IT_SERVER_URL").isBlank()
            ? SANDBOX.serverUrl() : URI.create(System.getenv("POL_IT_SERVER_URL").trim());
    static final String ENV = setting("POL_IT_ENV", SANDBOX.env());
    static final Map<String, String> PUBLIC_KEYS = System.getenv("POL_IT_PUBLIC_KEYS") == null
            || System.getenv("POL_IT_PUBLIC_KEYS").isBlank()
            ? SANDBOX.publicKeys() : VerifierConfig.parsePublicKeys(System.getenv("POL_IT_PUBLIC_KEYS"));
    static final List<String> ACCEPTED = Arrays.stream(setting("POL_IT_ACCEPTED", "all,review").split(","))
            .map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toList());
    /** A key with a known prefix that no customer has. */
    static final String UNKNOWN_KEY = setting("POL_IT_UNKNOWN_KEY", "KURKIK-REVIEW-00000000-0000-4000-8000-000000000000");

    static final AtomicInteger REQUESTS = new AtomicInteger();
    static final HttpTransport COUNTING = countingTransport();
    static final LeaseClient CLIENT = new LeaseClient(SERVER, COUNTING, Duration.ofSeconds(30));
    static final Verifier VERIFIER = new Verifier(verifierConfig(ACCEPTED));

    /** The online lease of POL_IT_KEY_ACTIVE, used to seed the cache in the "license ended" test. */
    static String activeOnlineLease;

    @TempDir
    static Path cacheDir;

    /** Without any sandbox key the suite is skipped, so a plain build never calls the sandbox. */
    @org.junit.jupiter.api.BeforeAll
    static void needsKeys() {
        assumeTrue(System.getenv().keySet().stream().anyMatch(n -> n.startsWith("POL_IT_KEY_")),
                "no POL_IT_KEY_* variables: integration tests skipped (sdk/TESTING.md)");
    }

    private static String setting(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    private static String key(String suffix) {
        String v = System.getenv("POL_IT_KEY_" + suffix);
        assumeTrue(v != null && !v.isBlank(), "POL_IT_KEY_" + suffix + " is not set");
        return v.trim();
    }

    private static HttpTransport countingTransport() {
        HttpTransport jdk = HttpTransport.jdk();
        return request -> {
            REQUESTS.incrementAndGet();
            return jdk.send(request);
        };
    }

    private static VerifierConfig verifierConfig(List<String> accepted) {
        return VerifierConfig.builder().publicKeys(PUBLIC_KEYS).environment(ENV).acceptedProducts(accepted).build();
    }

    private static LicensingConfig.Builder licensingConfig() {
        return LicensingConfig.builder()
                .verifier(verifierConfig(ACCEPTED))
                .serverUrl(SERVER)
                .namespace("it")
                .cacheDirectory(cacheDir)
                .environmentPrefixes("POL_IT_PRODUCT");
    }

    private static String issued(LeaseResponse response) {
        return assertInstanceOf(LeaseResponse.Issued.class, response, () -> "expected 200, got " + response).lease();
    }

    @Test
    @Order(1)
    void noLicense() throws IOException {
        InMemoryKeyStore store = new InMemoryKeyStore();
        try (Licensing licensing = Licensing.builder(licensingConfig().build()).keyStore(store).transport(COUNTING)
                .environment(name -> null).build()) {
            // 403: nothing stored, the product is refused.
            assertEquals(new SetResult.NoAccess("no_access"), licensing.set(UNKNOWN_KEY));
            assertTrue(store.keys().isEmpty());
            assertFalse(Files.exists(licensing.cacheFile(UNKNOWN_KEY)));
            assertFalse(licensing.check().licensed());
        }
        // 400: an unknown prefix is refused.
        assertEquals(new LeaseResponse.Rejected("unknown_prefix"), CLIENT.requestLease("NOPE-1", false));
    }

    @Test
    @Order(2)
    void activeLicenseAndOfflineKey() throws IOException {
        String key = key("ACTIVE");
        InMemoryKeyStore store = new InMemoryKeyStore();

        // Online lease through licence set.
        try (Licensing licensing = Licensing.builder(licensingConfig().build()).keyStore(store).transport(COUNTING)
                .environment(name -> null).build()) {
            SetResult.Stored stored = assertInstanceOf(SetResult.Stored.class, licensing.set(key));
            activeOnlineLease = stored.lease().token();
            assertTrue(stored.lease().holder().emailMasked().matches("^.•••@.+$"), stored.lease().holder().emailMasked());
            assertEquals(List.of(key), store.keys());
            assertTrue(licensing.check().licensed(), "the cached lease passes");
        }

        // Offline key, checked with the network blocked.
        String offline = issued(CLIENT.requestLease(key, true));
        Lease lease = assertInstanceOf(VerificationResult.Valid.class, VERIFIER.verify(offline, Instant.now())).lease();
        Map<String, String> env = new HashMap<>();
        env.put("POL_IT_PRODUCT_LICENSE_LEASE", offline);
        env.put("POL_IT_PRODUCT_LICENSE_KEY", key);
        try (Licensing blocked = Licensing.builder(licensingConfig().cacheDirectory(cacheDir.resolve("blocked")).build())
                .environment(env::get)
                .transport(request -> {
                    throw new AssertionError("no network allowed: " + request.uri());
                }).build()) {
            LicenseStatus status = blocked.check();
            assertTrue(status.licensed());
            assertEquals(Source.Kind.LEASE_VARIABLE, status.license().orElseThrow().source().kind());
        }

        // The offline key must be renewed: at exp + 1 s it is expired.
        Instant exp = lease.expiresAt();
        VerificationResult late = VERIFIER.verify(offline, exp.plusSeconds(1));
        assertEquals(Reason.EXPIRED, assertInstanceOf(VerificationResult.Invalid.class, late).reason());
        try (Licensing expired = Licensing.builder(licensingConfig().cacheDirectory(cacheDir.resolve("expired")).build())
                .environment(env::get).clock(java.time.Clock.fixed(exp.plusSeconds(1), java.time.ZoneOffset.UTC))
                .transport(request -> {
                    throw new java.net.ConnectException("offline");
                }).build()) {
            LicenseStatus status = expired.check();
            assertFalse(status.licensed());
            assertEquals("expired on " + exp, status.skipped().get(0).detail());
        }
        // Three days before exp: valid, ends soon.
        Instant soon = exp.minus(Duration.ofDays(3));
        assertTrue(VERIFIER.verify(offline, soon).valid());
        try (Licensing ending = Licensing.builder(licensingConfig().cacheDirectory(cacheDir.resolve("soon")).build())
                .environment(env::get).clock(java.time.Clock.fixed(soon, java.time.ZoneOffset.UTC)).build()) {
            assertTrue(ending.check().license().orElseThrow().endingSoon());
        }
        // last_seen a day ahead: clock set back.
        VerificationResult back = VERIFIER.verify(offline, Instant.now(), Instant.now().plus(Duration.ofDays(1)));
        assertEquals(Reason.CLOCK_SET_BACK, assertInstanceOf(VerificationResult.Invalid.class, back).reason());

        // Asking again gives a new valid key.
        String again = issued(CLIENT.requestLease(key, true));
        assertTrue(VERIFIER.verify(again, Instant.now()).valid());
    }

    @Test
    @Order(3)
    void licenseEnded() throws IOException {
        assumeTrue(activeOnlineLease != null, "needs the active license's lease");
        for (String suffix : List.of("ENDED", "REVOKED")) {
            String key;
            try {
                key = key(suffix);
            } catch (org.opentest4j.TestAbortedException e) {
                continue;
            }
            Map<String, String> env = Map.of("POL_IT_PRODUCT_LICENSE_KEY", key);
            try (Licensing licensing = Licensing.builder(licensingConfig().build()).transport(COUNTING)
                    .environment(env::get).build()) {
                licensing.cache().write(key, new CacheEntry(activeOnlineLease, 0, LastResult.ISSUED));
                assertTrue(licensing.check().licensed(), "the cached lease works until the renewal answers");
                assertTrue(licensing.awaitIdle(Duration.ofSeconds(30)));
                CacheEntry entry = licensing.cache().read(key).orElseThrow();
                assertNull(entry.lease(), suffix + ": 403 deletes the cached lease");
                assertEquals(LastResult.NO_ACCESS, entry.lastResult());
                assertFalse(licensing.check().licensed());
            }
        }
    }

    @Test
    @Order(4)
    void cliOnlyKeyIsNotAccepted() {
        String lease = issued(CLIENT.requestLease(key("CLI_ONLY"), false));
        VerificationResult r = VERIFIER.verify(lease, Instant.now());
        assertEquals(Reason.NO_ACCEPTED_PRODUCT, assertInstanceOf(VerificationResult.Invalid.class, r).reason());
    }

    @Test
    @Order(5)
    void asyncapiGetsNoOfflineKey() {
        String key = key("ASYNCAPI");
        String lease = issued(CLIENT.requestLease(key, false));
        VerificationResult.Invalid r = assertInstanceOf(VerificationResult.Invalid.class, VERIFIER.verify(lease, Instant.now()));
        assertEquals(Reason.NO_ACCEPTED_PRODUCT, r.reason(), "signature and environment pass");
        Set<String> products = new LinkedHashSet<>(r.lease().products());
        assertTrue(new Verifier(verifierConfig(List.copyOf(products))).verify(lease, Instant.now()).valid());
        assertEquals(new LeaseResponse.Rejected("unknown_prefix"), CLIENT.requestLease(key, true));
    }

    @Test
    @Order(6)
    void trial() {
        String lease = issued(CLIENT.requestLease(key("TRIAL"), false));
        Lease l = assertInstanceOf(VerificationResult.Valid.class, VERIFIER.verify(lease, Instant.now())).lease();
        assertEquals("trial", l.basis());
        assertTrue(l.expiresAt().isBefore(Instant.now().plus(Duration.ofDays(14)).plus(Duration.ofMinutes(5))),
                "exp no later than the trial's end");
    }

    @Test
    @Order(7)
    void requestBudget() {
        assertTrue(REQUESTS.get() <= 12, REQUESTS.get() + " requests");
    }
}
