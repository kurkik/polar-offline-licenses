package io.github.kurkik.offlinelicenses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kurkik.offlinelicenses.FakeServer.Answer;
import io.github.kurkik.offlinelicenses.internal.Json;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Licensing against a fake server: docs/validating.md, Tests, and the cache file rules. */
class LicensingTest {
    static final long NOW = 1_798_761_600L;
    static final String KEY = "ACME-REVIEW-0001";
    static final Duration DAY = Duration.ofDays(1);

    @TempDir
    Path dir;

    final TestSigner signer = new TestSigner("unit-1");
    final MutableClock clock = new MutableClock(Instant.ofEpochSecond(NOW));
    final Map<String, String> env = new HashMap<>();
    final InMemoryKeyStore store = new InMemoryKeyStore();
    final FakeServer server;
    final List<Licensing> made = new ArrayList<>();

    LicensingTest() throws IOException {
        server = new FakeServer();
    }

    @AfterEach
    void stop() {
        made.forEach(l -> l.awaitIdle(Duration.ofSeconds(5)));
        made.forEach(Licensing::close);
        server.close();
    }

    private LicensingConfig.Builder config() {
        return LicensingConfig.builder()
                .verifier(signer.config())
                .serverUrl(server.url())
                .namespace("review")
                .cacheDirectory(dir)
                .environmentPrefixes("ACME_REVIEW", "ACME");
    }

    private Licensing licensing() {
        return licensing(b -> { });
    }

    private Licensing licensing(Consumer<LicensingConfig.Builder> tweak) {
        LicensingConfig.Builder b = config();
        tweak.accept(b);
        Licensing l = Licensing.builder(b.build()).keyStore(store).environment(env::get).clock(clock).build();
        made.add(l);
        return l;
    }

    /** A lease for product {@code all}, issued an hour ago, valid for {@code days}, with a distinguishing lic. */
    private String lease(String lic, long days) {
        Map<String, Object> c = TestSigner.claims(NOW - 3600, days * 86400);
        c.put("lic", lic);
        return signer.sign(c);
    }

    private CacheEntry cached(String key) {
        return new LeaseCache(dir, "review").read(key).orElse(null);
    }

    private void seed(String key, String lease, long attemptedAt, LastResult result) throws IOException {
        new LeaseCache(dir, "review").write(key, new CacheEntry(lease, attemptedAt, result));
    }

    // ----------------------------------------------------------------------------------------------- sources

    @Test
    void productSpecificVariableWins() {
        env.put("ACME_REVIEW_LICENSE_LEASE", lease("specific", 15));
        env.put("ACME_LICENSE_LEASE", lease("shared", 15));
        LicenseStatus s = licensing().check();
        assertEquals("specific", s.lease().orElseThrow().lic());
        assertEquals(new Source(Source.Kind.LEASE_VARIABLE, "ACME_REVIEW_LICENSE_LEASE", true, null),
                s.license().orElseThrow().source());
        assertEquals(1, s.licenses().size(), "check() stops at the first passing source");
        assertEquals(0, server.count.get());
    }

    @Test
    void invalidOfflineKeyFallsThroughToTheNextSource() throws IOException {
        Map<String, Object> expired = TestSigner.claims(NOW - 40 * 86400, 10 * 86400);
        env.put("ACME_REVIEW_LICENSE_LEASE", signer.sign(expired));
        env.put("ACME_LICENSE_LEASE", "garbage");
        Path file = dir.resolve("offline.key");
        Files.writeString(file, lease("from-file", 15) + "\n");
        env.put("ACME_LICENSE_LEASE_FILE", " " + file + " ");
        LicenseStatus s = licensing().check();
        assertEquals("from-file", s.lease().orElseThrow().lic());
        assertEquals(Source.Kind.LEASE_FILE, s.license().orElseThrow().source().kind());
        assertEquals(file, s.license().orElseThrow().source().file());
        assertEquals(2, s.skipped().size());
        LicenseStatus.Skipped first = s.skipped().get(0);
        assertEquals(Reason.EXPIRED, first.reason());
        assertNotNull(first.lease(), "an expired key's lease is reported, so the product can say when it ended");
        assertTrue(first.detail().startsWith("expired on "));
        assertEquals(Reason.MALFORMED, s.skipped().get(1).reason());
    }

    @Test
    void unreadableLeaseFileIsSkipped() {
        env.put("ACME_LICENSE_LEASE_FILE", dir.resolve("missing").toString());
        store.save(lease("stored", 15));
        LicenseStatus s = licensing().check();
        assertEquals("stored", s.lease().orElseThrow().lic());
        assertEquals(Source.Kind.KEY_STORE, s.license().orElseThrow().source().kind());
        assertTrue(s.license().orElseThrow().source().offlineKey());
        assertTrue(s.skipped().get(0).detail().startsWith("cannot read "));
    }

    @Test
    void offlineKeyNeverTouchesTheNetwork() {
        env.put("ACME_LICENSE_LEASE", lease("offline", 15));
        env.put("ACME_LICENSE_KEY", KEY);
        store.save("ACME-REVIEW-0002");
        assertTrue(licensing().check().licensed());
        assertEquals(0, server.count.get());
    }

    @Test
    void blankVariablesAreUnset() {
        env.put("ACME_REVIEW_LICENSE_LEASE", "  ");
        env.put("ACME_LICENSE_KEY", "\n");
        LicenseStatus s = licensing().check();
        assertFalse(s.licensed());
        assertTrue(s.skipped().isEmpty());
    }

    @Test
    void keyStoreFailureIsReported() {
        Licensing l = Licensing.builder(config().build()).environment(env::get).clock(clock)
                .keyStore(new KeyStore() {
                    @Override
                    public List<String> keys() throws IOException {
                        throw new IOException("locked");
                    }

                    @Override
                    public void save(String key) {
                    }

                    @Override
                    public void delete(String key) {
                    }
                }).build();
        made.add(l);
        LicenseStatus s = l.check();
        assertFalse(s.licensed());
        assertEquals("cannot read the key store: locked", s.skipped().get(0).detail());
    }

    @Test
    void prefixNotAcceptedIsRefusedLocally() {
        env.put("ACME_LICENSE_KEY", "OTHER-1");
        LicenseStatus s = licensing(b -> b.keyPrefixes("ACME-REVIEW-", "ACME-ALL-")).check();
        assertFalse(s.licensed());
        assertEquals("the license key's prefix is not accepted", s.skipped().get(0).detail());
        assertEquals(0, server.count.get());
    }

    // ------------------------------------------------------------------------------------------ license keys

    @Test
    void noLeaseIsFetchedBeforeTheCheckReturns() throws Exception {
        env.put("ACME_LICENSE_KEY", "  " + KEY + "\n");
        server.answer(Answer.lease(lease("fetched", 15)));
        LicenseStatus s = licensing().check();
        assertEquals("fetched", s.lease().orElseThrow().lic());
        assertEquals(Source.Kind.KEY_VARIABLE, s.license().orElseThrow().source().kind());
        assertEquals(dir.resolve(LeaseCache.fileName("review", KEY)), s.license().orElseThrow().source().file());
        assertEquals(1, server.count.get());
        assertEquals(KEY, ((Map<?, ?>) Json.parse(server.requests.get(0).body())).get("key"));
        CacheEntry entry = cached(KEY);
        assertEquals(s.lease().orElseThrow().token(), entry.lease());
        assertEquals(NOW, entry.renewalAttemptedAt());
        assertEquals(LastResult.ISSUED, entry.lastResult());
        assertEquals(Instant.ofEpochSecond(NOW), new LastSeen(dir, "review").read().orElseThrow());
    }

    @Test
    void validCachedLeaseNeverWaitsOnTheNetwork() throws IOException {
        env.put("ACME_LICENSE_KEY", KEY);
        seed(KEY, lease("cached", 15), NOW - 2 * 86400, LastResult.ISSUED);
        server.answer(new Answer(200, "{\"lease\":\"" + lease("renewed", 15) + "\"}", 2000));
        Licensing l = licensing();
        long start = System.nanoTime();
        LicenseStatus s = l.check();
        long tookMillis = (System.nanoTime() - start) / 1_000_000;
        assertEquals("cached", s.lease().orElseThrow().lic());
        assertTrue(tookMillis < 1000, "check took " + tookMillis + " ms");
        assertTrue(l.awaitIdle(Duration.ofSeconds(10)));
        assertEquals(1, server.count.get());
        assertEquals("renewed", l.verifier().verify(cached(KEY).lease(), clock.instant()).leaseIfSigned()
                .orElseThrow().lic(), "a 200 that passes the check replaces the lease");
        assertEquals("renewed", l.check().lease().orElseThrow().lic());
        assertTrue(l.awaitIdle(Duration.ofSeconds(1)));
        assertEquals(1, server.count.get(), "renewed once");
    }

    @Test
    void notDueNoRequest() throws IOException {
        env.put("ACME_LICENSE_KEY", KEY);
        seed(KEY, lease("cached", 15), NOW - 86400 + 1, LastResult.ISSUED);
        Licensing l = licensing();
        assertTrue(l.check().licensed());
        assertTrue(l.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(0, server.count.get());
    }

    @Test
    void renewalAttemptIsRecordedBeforeTheRequest() throws IOException {
        env.put("ACME_LICENSE_KEY", KEY);
        seed(KEY, lease("cached", 15), 0, null);
        AtomicLong seenAttempt = new AtomicLong(-1);
        server.handler = r -> {
            seenAttempt.set(cached(KEY).renewalAttemptedAt());
            return Answer.of(503, "");
        };
        Licensing l = licensing();
        assertTrue(l.check().licensed());
        assertTrue(l.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(NOW, seenAttempt.get());
    }

    @Test
    void forbiddenDeletesTheCachedLease() throws IOException {
        env.put("ACME_LICENSE_KEY", KEY);
        seed(KEY, lease("cached", 15), NOW - 86400, LastResult.ISSUED);
        server.answer(Answer.of(403, "{\"error\":\"no_access\"}"));
        Licensing l = licensing();
        assertTrue(l.check().licensed(), "the renewal runs in the background");
        assertTrue(l.awaitIdle(Duration.ofSeconds(5)));
        CacheEntry entry = cached(KEY);
        assertNull(entry.lease());
        assertEquals(LastResult.NO_ACCESS, entry.lastResult());
        assertEquals(NOW, entry.renewalAttemptedAt());
        assertFalse(Files.readString(new LeaseCache(dir, "review").file(KEY)).contains("\"lease\""));

        // Refused: not asked again until the renewal interval has passed.
        LicenseStatus s = l.check();
        assertFalse(s.licensed());
        assertEquals(LastResult.NO_ACCESS, s.skipped().get(0).lastResult());
        assertEquals(1, server.count.get());
        clock.advance(DAY);
        assertFalse(l.check().licensed());
        assertEquals(2, server.count.get());
    }

    static Stream<Arguments> keepingAnswers() {
        return Stream.of(
                Arguments.of("400", Answer.of(400, "{\"error\":\"unknown_prefix\"}"), LastResult.REJECTED),
                Arguments.of("429", Answer.of(429, "slow down"), LastResult.UNAVAILABLE),
                Arguments.of("500", Answer.of(500, "{\"error\":\"internal\"}"), LastResult.UNAVAILABLE),
                Arguments.of("502", Answer.of(502, "{\"error\":\"upstream\"}"), LastResult.UNAVAILABLE),
                Arguments.of("200 without lease", Answer.of(200, "{}"), LastResult.UNAVAILABLE),
                Arguments.of("timeout", new Answer(200, "{}", 3000), LastResult.UNAVAILABLE));
    }

    @ParameterizedTest(name = "{0} keeps the cached lease")
    @MethodSource("keepingAnswers")
    void otherAnswersKeepTheCachedLease(String name, Answer answer, LastResult expected) throws IOException {
        env.put("ACME_LICENSE_KEY", KEY);
        String token = lease("cached", 15);
        seed(KEY, token, 0, LastResult.ISSUED);
        server.answer(answer);
        Licensing l = licensing(b -> b.requestTimeout(Duration.ofMillis(300)));
        assertTrue(l.check().licensed());
        assertTrue(l.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(new CacheEntry(token, NOW, expected), cached(KEY));
        assertTrue(l.check().licensed());
    }

    @Test
    void noNetworkKeepsTheCachedLease() throws IOException {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        env.put("ACME_LICENSE_KEY", KEY);
        String token = lease("cached", 15);
        seed(KEY, token, 0, LastResult.ISSUED);
        Licensing l = licensing(b -> b.serverUrl(URI.create("http://127.0.0.1:" + port)));
        assertTrue(l.check().licensed());
        assertTrue(l.awaitIdle(Duration.ofSeconds(10)));
        assertEquals(new CacheEntry(token, NOW, LastResult.UNAVAILABLE), cached(KEY));
    }

    @Test
    void issuedLeaseFailingTheCheckIsNotStored() throws IOException {
        env.put("ACME_LICENSE_KEY", KEY);
        String token = lease("cached", 15);
        seed(KEY, token, 0, LastResult.ISSUED);
        Map<String, Object> other = TestSigner.claims(NOW, 15 * 86400);
        other.put("env", "production");
        server.answer(Answer.lease(signer.sign(other)));
        Licensing l = licensing();
        assertTrue(l.check().licensed());
        assertTrue(l.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(new CacheEntry(token, NOW, LastResult.ISSUED), cached(KEY));
    }

    @Test
    void atMostOneRenewalPerIntervalEvenWhenItFails() throws IOException {
        env.put("ACME_LICENSE_KEY", KEY);
        seed(KEY, lease("cached", 15), 0, LastResult.ISSUED);
        server.answer(Answer.of(500, "{\"error\":\"internal\"}"));
        Licensing l = licensing();
        for (int i = 0; i < 5; i++) {
            assertTrue(l.check().licensed());
            assertTrue(l.awaitIdle(Duration.ofSeconds(5)));
            clock.advance(Duration.ofHours(4));
        }
        assertEquals(1, server.count.get(), "5 checks over 16 hours");
        clock.set(Instant.ofEpochSecond(NOW).plus(DAY));
        assertTrue(l.check().licensed());
        assertTrue(l.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(2, server.count.get());
    }

    @Test
    void concurrentChecksStartOneRenewal() throws Exception {
        env.put("ACME_LICENSE_KEY", KEY);
        seed(KEY, lease("cached", 15), 0, LastResult.ISSUED);
        server.answer(new Answer(500, "{}", 500));
        Licensing l = licensing();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Thread t = new Thread(l::check);
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) {
            t.join();
        }
        assertTrue(l.awaitIdle(Duration.ofSeconds(5)));
        assertEquals(1, server.count.get());
    }

    @Test
    void firstFetchWaitsAtMostFirstFetchTimeout() {
        env.put("ACME_LICENSE_KEY", KEY);
        server.answer(new Answer(200, "{\"lease\":\"" + lease("late", 15) + "\"}", 3000));
        Licensing l = licensing(b -> b.firstFetchTimeout(Duration.ofMillis(300)));
        long start = System.nanoTime();
        LicenseStatus s = l.check();
        long tookMillis = (System.nanoTime() - start) / 1_000_000;
        assertFalse(s.licensed());
        assertTrue(tookMillis < 2000, "check took " + tookMillis + " ms");
        assertEquals("no usable lease; the server answered timeout", s.skipped().get(0).detail());
        assertEquals(LastResult.UNAVAILABLE, s.skipped().get(0).lastResult());
    }

    @Test
    void expiredCachedLeaseIsFetchedAgain() throws IOException {
        env.put("ACME_LICENSE_KEY", KEY);
        Map<String, Object> old = TestSigner.claims(NOW - 30 * 86400, 15 * 86400);
        seed(KEY, signer.sign(old), NOW - 3600, LastResult.ISSUED);
        server.answer(Answer.lease(lease("fresh", 15)));
        LicenseStatus s = licensing().check();
        assertEquals("fresh", s.lease().orElseThrow().lic());
        assertEquals(1, server.count.get());
    }

    @Test
    void unavailableWithoutLeaseIsTriedAgainNextRun() {
        env.put("ACME_LICENSE_KEY", KEY);
        server.answer(Answer.of(503, ""));
        Licensing l = licensing();
        assertFalse(l.check().licensed());
        assertFalse(l.check().licensed());
        assertEquals(2, server.count.get());
    }

    @Test
    void forbiddenFirstFetchStoresNothingUsable() {
        env.put("ACME_LICENSE_KEY", KEY);
        server.answer(Answer.of(403, "{\"error\":\"no_access\"}"));
        LicenseStatus s = licensing().check();
        assertFalse(s.licensed());
        assertEquals("no usable lease; the server answered 403 no_access", s.skipped().get(0).detail());
        assertNull(cached(KEY).lease());
    }

    // ---------------------------------------------------------------------------------------- clock, last seen

    @Test
    void clockSetBack() throws IOException {
        env.put("ACME_LICENSE_LEASE", lease("offline", 15));
        env.put("ACME_LICENSE_KEY", KEY);
        seed(KEY, lease("cached", 15), NOW, LastResult.ISSUED);
        new LastSeen(dir, "review").record(Instant.ofEpochSecond(NOW + 86400));
        LicenseStatus s = licensing().check();
        assertFalse(s.licensed());
        assertEquals(Reason.CLOCK_SET_BACK, s.skipped().get(0).reason());
        assertEquals(Reason.CLOCK_SET_BACK, s.skipped().get(1).reason());
        assertEquals(0, server.count.get(), "a new lease can't fix the clock");
    }

    @Test
    void lastSeenIsRecordedAtMostHourly() throws IOException {
        env.put("ACME_LICENSE_LEASE", lease("offline", 15));
        Licensing l = licensing();
        LastSeen lastSeen = new LastSeen(dir, "review");
        assertTrue(l.check().licensed());
        assertEquals(Instant.ofEpochSecond(NOW), lastSeen.read().orElseThrow());
        clock.advance(Duration.ofMinutes(59));
        l.check();
        assertEquals(Instant.ofEpochSecond(NOW), lastSeen.read().orElseThrow());
        clock.advance(Duration.ofMinutes(1));
        l.check();
        assertEquals(Instant.ofEpochSecond(NOW + 3600), lastSeen.read().orElseThrow());
    }

    @Test
    void failingCheckDoesNotRecordLastSeen() {
        env.put("ACME_LICENSE_LEASE", "x.y.z");
        licensing().check();
        assertTrue(new LastSeen(dir, "review").read().isEmpty());
    }

    @Test
    void endingSoonOnlyForOfflineKeys() throws IOException {
        Map<String, Object> c = TestSigner.claims(NOW - 3600, 3600 + 2 * 86400);
        String token = signer.sign(c);
        env.put("ACME_LICENSE_LEASE", token);
        assertTrue(licensing().check().license().orElseThrow().endingSoon());
        env.clear();
        env.put("ACME_LICENSE_KEY", KEY);
        seed(KEY, token, NOW, LastResult.ISSUED);
        assertFalse(licensing().check().license().orElseThrow().endingSoon());
    }

    // ---------------------------------------------------------------------------------------- status, all

    @Test
    void statusUsesNoNetworkAndWritesNothing() throws IOException {
        env.put("ACME_LICENSE_KEY", KEY);
        store.save("ACME-REVIEW-0002");
        seed(KEY, lease("cached", 15), 0, LastResult.ISSUED);
        Licensing l = licensing();
        LicenseStatus s = l.status();
        assertTrue(s.licensed());
        assertEquals(1, s.skipped().size());
        assertEquals("no cached lease", s.skipped().get(0).detail());
        assertTrue(l.awaitIdle(Duration.ofSeconds(1)));
        assertEquals(0, server.count.get());
        assertTrue(new LastSeen(dir, "review").read().isEmpty());
        assertEquals(0, cached(KEY).renewalAttemptedAt());
    }

    @Test
    void checkAllUnitesProducts() {
        Map<String, Object> review = TestSigner.claims(NOW - 3600, 15 * 86400);
        review.put("products", List.of("review"));
        Map<String, Object> cli = TestSigner.claims(NOW - 3600, 15 * 86400);
        cli.put("products", List.of("cli"));
        store.save(signer.sign(review));
        store.save(signer.sign(cli));
        Licensing l = licensing(b -> b.verifier(signer.config("all", "review", "cli")));
        assertEquals(Set.of("review"), l.check().products());
        LicenseStatus all = l.checkAll();
        assertEquals(Set.of("review", "cli"), all.products());
        assertTrue(all.unlocks("all", "cli"));
        assertFalse(all.unlocks("asyncapi"));
    }

    // ------------------------------------------------------------------------------------------- set, clear

    @Test
    void setOfflineKey() throws IOException {
        Licensing l = licensing();
        SetResult ok = l.set(lease("offline", 15) + "\n");
        assertTrue(ok.stored());
        assertTrue(assertInstanceOf(SetResult.Stored.class, ok).offlineKey());
        assertEquals(1, store.keys().size());
        Map<String, Object> expired = TestSigner.claims(NOW - 40 * 86400, 86400);
        assertEquals(Reason.EXPIRED, assertInstanceOf(SetResult.Invalid.class, l.set(signer.sign(expired))).reason());
        assertEquals(1, store.keys().size());
        assertEquals(0, server.count.get());
    }

    @Test
    void setLicenseKey() throws IOException {
        Licensing l = licensing(b -> b.keyPrefixes("ACME-"));
        assertEquals(new SetResult.Rejected("unknown_prefix"), l.set("OTHER-1"));
        assertEquals(0, server.count.get());

        server.answer(Answer.of(400, "{\"error\":\"unknown_prefix\"}"));
        assertEquals(new SetResult.Rejected("unknown_prefix"), l.set("ACME-NOPE-1"));

        seed("ACME-GONE-1", lease("old", 15), NOW - 3600, LastResult.ISSUED);
        server.answer(Answer.of(403, "{\"error\":\"no_access\"}"));
        assertEquals(new SetResult.NoAccess("no_access"), l.set("ACME-GONE-1"));
        assertNull(cached("ACME-GONE-1"), "403 deletes the cached lease");

        Map<String, Object> wrong = TestSigner.claims(NOW, 86400);
        wrong.put("products", List.of("cli"));
        server.answer(Answer.lease(signer.sign(wrong)));
        assertEquals(Reason.NO_ACCEPTED_PRODUCT,
                assertInstanceOf(SetResult.Invalid.class, l.set("ACME-CLI-1")).reason());
        assertTrue(store.keys().isEmpty());

        server.answer(Answer.lease(lease("set", 15)));
        SetResult.Stored stored = assertInstanceOf(SetResult.Stored.class, l.set(" " + KEY + " "));
        assertEquals("set", stored.lease().lic());
        assertEquals(List.of(KEY), store.keys());
        assertEquals(new CacheEntry(stored.lease().token(), NOW, LastResult.ISSUED), cached(KEY));

        server.answer(Answer.of(503, ""));
        assertInstanceOf(SetResult.StoredWithoutLease.class, l.set("ACME-REVIEW-0003"));
        assertEquals(List.of(KEY, "ACME-REVIEW-0003"), store.keys());
    }

    @Test
    void clearRemovesKeyAndCache() throws IOException {
        store.save(KEY);
        seed(KEY, lease("cached", 15), NOW, LastResult.ISSUED);
        Licensing l = licensing();
        assertTrue(Files.exists(l.cacheFile(KEY)));
        l.clear(KEY + "\n");
        assertTrue(store.keys().isEmpty());
        assertFalse(Files.exists(l.cacheFile(KEY)));
    }

    @Test
    void describeAndRenew() throws IOException {
        Licensing l = licensing();
        CacheDescription none = l.describe(KEY);
        assertEquals(dir.resolve(LeaseCache.fileName("review", KEY)), none.file());
        assertNull(none.entry());
        assertNull(none.check());

        server.answer(Answer.lease(lease("renewed", 15)));
        RenewalResult r = l.renew(KEY);
        assertEquals("renewed", r.lease().orElseThrow().lic());
        CacheDescription d = l.describe(KEY);
        assertEquals(LastResult.ISSUED, d.entry().lastResult());
        assertTrue(d.check().valid());
    }

    // ---------------------------------------------------------------------------------- shared files, executor

    @Test
    @SuppressWarnings("unchecked")
    void readsTheSharedCacheFileFromTheVectors() throws IOException {
        Map<String, Object> cache = (Map<String, Object>) VectorsTest.VECTORS.get("cache");
        Files.writeString(dir.resolve((String) cache.get("file_name")), Json.write(cache.get("file_content")));
        Files.writeString(dir.resolve((String) cache.get("last_seen_file_name")),
                (String) cache.get("last_seen_file_content"));
        String key = (String) cache.get("key");
        env.put("ACME_LICENSE_KEY", key);
        // The vectors' last-seen time; renewal_attempted_at is a day earlier, so stretch the interval.
        clock.set(Instant.ofEpochSecond(1798761600L));
        LicensingConfig config = config()
                .renewInterval(Duration.ofDays(2))
                .namespace((String) cache.get("namespace"))
                .verifier(VerifierConfig.builder().publicKeys((Map<String, String>) VectorsTest.VECTORS.get("public_keys"))
                        .environment("test").acceptedProducts("all").build())
                .build();
        Licensing l = Licensing.builder(config).environment(env::get).clock(clock).keyStore(store).build();
        made.add(l);
        LicenseStatus s = l.check();
        assertTrue(s.licensed(), () -> s.skipped().toString());
        assertEquals("Jane D. (j•••@example.com)", s.lease().orElseThrow().holderText());
        assertTrue(l.awaitIdle(Duration.ofSeconds(1)));
        assertEquals(0, server.count.get(), "attempted a day ago, interval two days: not due");
    }

    @Test
    void callerExecutorRunsRenewals() throws IOException {
        env.put("ACME_LICENSE_KEY", KEY);
        seed(KEY, lease("cached", 15), 0, LastResult.ISSUED);
        server.answer(Answer.of(500, "{}"));
        List<Runnable> queued = new ArrayList<>();
        Licensing l = Licensing.builder(config().build()).environment(env::get).clock(clock).keyStore(store)
                .executor(queued::add).build();
        assertTrue(l.check().licensed());
        assertEquals(1, queued.size());
        assertFalse(l.awaitIdle(Duration.ofMillis(50)), "queued, not run yet");
        l.check();
        assertEquals(1, queued.size(), "one renewal in flight per key");
        queued.get(0).run();
        assertTrue(l.awaitIdle(Duration.ofSeconds(1)));
        assertEquals(1, server.count.get());
        l.close();
    }

    @Test
    void closedLicensingStillChecks() throws IOException {
        env.put("ACME_LICENSE_KEY", KEY);
        seed(KEY, lease("cached", 15), 0, LastResult.ISSUED);
        Licensing l = licensing();
        l.close();
        assertTrue(l.check().licensed());
        assertTrue(l.awaitIdle(Duration.ofSeconds(1)));
        assertEquals(0, server.count.get(), "no renewal after close");
    }

    @Test
    void configValidation() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> config().namespace("../x").build());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> config().renewInterval(Duration.ZERO).build());
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class,
                () -> LicensingConfig.builder().namespace("x").build());
        LicensingConfig c = config().build();
        assertEquals(List.of("ACME_REVIEW_LICENSE_LEASE", "ACME_LICENSE_LEASE"), c.leaseVariables());
        assertEquals(List.of("ACME_REVIEW_LICENSE_LEASE_FILE", "ACME_LICENSE_LEASE_FILE"), c.leaseFileVariables());
        assertEquals(List.of("ACME_REVIEW_LICENSE_KEY", "ACME_LICENSE_KEY"), c.keyVariables());
        assertEquals(Duration.ofDays(1), c.renewInterval());
        assertEquals(Duration.ofSeconds(10), c.firstFetchTimeout());
        assertEquals(Duration.ofDays(3), c.endingSoon());
    }
}
