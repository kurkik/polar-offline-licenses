package io.github.kurkik.offlinelicenses.kotlin

import io.github.kurkik.offlinelicenses.CacheEntry
import io.github.kurkik.offlinelicenses.Deployments
import io.github.kurkik.offlinelicenses.HttpTransport
import io.github.kurkik.offlinelicenses.InMemoryKeyStore
import io.github.kurkik.offlinelicenses.LastResult
import io.github.kurkik.offlinelicenses.LeaseResponse
import io.github.kurkik.offlinelicenses.Licensing
import io.github.kurkik.offlinelicenses.Reason
import io.github.kurkik.offlinelicenses.SetResult
import io.github.kurkik.offlinelicenses.Source
import io.github.kurkik.offlinelicenses.VerificationResult
import io.github.kurkik.offlinelicenses.Verifier
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.io.TempDir
import java.net.ConnectException
import java.net.URI
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Integration tests against a deployed sandbox server (sdk/TESTING.md), run by `./gradlew integrationTest`. Each test
 * is skipped when its `POL_IT_KEY_*` variable is unset. The whole suite makes 11 requests (the server allows 20 a
 * minute). Keys are never printed.
 */
@Tag("integration")
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class SandboxIT {
    companion object {
        /** Defaults: the SDK's built-in sandbox deployment (from licensing.config.json); POL_IT_* override it. */
        private val SANDBOX = Deployments.get("sandbox")

        private fun setting(name: String): String? = System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }

        private val SERVER: URI = setting("POL_IT_SERVER_URL")?.let(URI::create) ?: SANDBOX.serverUrl()
        private val ACCEPTED: List<String> =
            (setting("POL_IT_ACCEPTED") ?: "all,review").split(",").map { it.trim() }.filter { it.isNotEmpty() }

        /** A key with a known prefix that no customer has. */
        private val UNKNOWN_KEY = setting("POL_IT_UNKNOWN_KEY") ?: "KURKIK-REVIEW-00000000-0000-4000-8000-000000000000"

        private val REQUESTS = AtomicInteger()
        private val COUNTING: HttpTransport = HttpTransport.jdk().let { jdk ->
            HttpTransport { request -> REQUESTS.incrementAndGet(); jdk.send(request) }
        }
        private val CLIENT = LeaseClient(SERVER.toString(), COUNTING, 30.seconds)
        private val VERIFIER: Verifier = verifierFor(ACCEPTED)

        /** The online lease of POL_IT_KEY_ACTIVE, used to seed the cache in the "license ended" test. */
        private var activeOnlineLease: String? = null

        @TempDir
        @JvmStatic
        lateinit var cacheDir: Path

        /** Without any sandbox key the suite is skipped, so a plain build never calls the sandbox. */
        @BeforeAll
        @JvmStatic
        fun needsKeys() {
            assumeTrue(System.getenv().keys.any { it.startsWith("POL_IT_KEY_") }) {
                "no POL_IT_KEY_* variables: integration tests skipped (sdk/TESTING.md)"
            }
        }

        private fun verifierFor(accepted: List<String>): Verifier = verifier {
            val keys = setting("POL_IT_PUBLIC_KEYS")
            if (keys == null) deployment(SANDBOX) else publicKeys(keys)
            environment = setting("POL_IT_ENV") ?: SANDBOX.env()
            acceptedProducts(accepted)
        }

        private fun key(suffix: String): String {
            val v = setting("POL_IT_KEY_$suffix")
            assumeTrue(v != null) { "POL_IT_KEY_$suffix is not set" }
            return v!!
        }

        private fun issued(response: LeaseResponse): String =
            assertIs<LeaseResponse.Issued>(response, "expected 200, got $response").lease()
    }

    private fun start(dir: Path = cacheDir, block: LicensingBuilder.() -> Unit): Licensing = licensing {
        verifier = VERIFIER.config()
        serverUrl = SERVER
        namespace = "it"
        cacheDirectory = dir
        environmentPrefixes("POL_IT_PRODUCT")
        environment = { null }
        transport = COUNTING
        block()
    }

    @Test
    @Order(1)
    fun noLicense() {
        val store = InMemoryKeyStore()
        start { keyStore = store }.use { l ->
            // 403: nothing stored, the product is refused.
            assertEquals(SetResult.NoAccess("no_access"), l.set(UNKNOWN_KEY))
            assertTrue(store.keys().isEmpty())
            assertFalse(l.cacheFile(UNKNOWN_KEY).exists())
            assertFalse(l.check().licensed())
        }
        // 400: an unknown prefix is refused.
        assertEquals(LeaseResponse.Rejected("unknown_prefix"), CLIENT.requestLease("NOPE-1", false))
    }

    @Test
    @Order(2)
    fun activeLicenseAndOfflineKey() {
        val key = key("ACTIVE")
        val store = InMemoryKeyStore()

        // Online lease through licence set.
        start { keyStore = store }.use { l ->
            val stored = assertIs<SetResult.Stored>(l.set(key))
            activeOnlineLease = stored.lease().token()
            val masked = stored.lease().holder().emailMasked()
            assertTrue(masked != null && Regex("^.•••@.+$").matches(masked), "masked email has the form y•••@domain")
            assertEquals(listOf(key), store.keys())
            assertTrue(l.check().licensed(), "the cached lease passes")
        }

        // Offline key, checked with the network blocked.
        val offline = issued(CLIENT.requestLease(key, true))
        val lease = assertNotNull(VERIFIER.verify(offline).leaseOrNull())
        val env = mapOf("POL_IT_PRODUCT_LICENSE_LEASE" to offline, "POL_IT_PRODUCT_LICENSE_KEY" to key)
        start(cacheDir.resolve("blocked")) {
            environment(env)
            transport = HttpTransport { error("no network allowed: ${it.uri()}") }
        }.use { l ->
            val license = assertNotNull(l.check().licenseOrNull())
            assertEquals(Source.Kind.LEASE_VARIABLE, license.source().kind())
        }

        // The offline key must be renewed: at exp + 1 s it is expired.
        val exp = lease.expiresAt()
        assertEquals(Reason.EXPIRED, VERIFIER.verify(offline, exp.plusSeconds(1)).reasonOrNull())
        start(cacheDir.resolve("expired")) {
            environment(env)
            clock = java.time.Clock.fixed(exp.plusSeconds(1), ZoneOffset.UTC)
            transport = HttpTransport { throw ConnectException("offline") }
        }.use { l ->
            val status = l.check()
            assertFalse(status.licensed())
            assertEquals("expired on $exp", status.skipped().first().detail())
        }
        // Three days before exp: valid, ends soon.
        val soon = exp.minusSeconds(3.days.inWholeSeconds)
        assertNotNull(VERIFIER.verify(offline, soon).leaseOrNull())
        start(cacheDir.resolve("soon")) {
            environment(env)
            clock = java.time.Clock.fixed(soon, ZoneOffset.UTC)
        }.use { l -> assertTrue(l.check().licenseOrNull()!!.endingSoon()) }
        // last_seen a day ahead: clock set back.
        val now = Instant.now()
        assertEquals(Reason.CLOCK_SET_BACK, VERIFIER.verify(offline, now, now.plusSeconds(86_400)).reasonOrNull())

        // Asking again gives a new valid key.
        assertNotNull(VERIFIER.verify(issued(CLIENT.requestLease(key, true))).leaseOrNull())
    }

    @Test
    @Order(3)
    fun licenseEnded() {
        val seed = activeOnlineLease
        assumeTrue(seed != null) { "needs the active license's lease" }
        for (suffix in listOf("ENDED", "REVOKED")) {
            val key = setting("POL_IT_KEY_$suffix") ?: continue
            start { environment(mapOf("POL_IT_PRODUCT_LICENSE_KEY" to key)) }.use { l ->
                l.cache().write(key, CacheEntry(seed, 0, LastResult.ISSUED))
                assertTrue(l.check().licensed(), "the cached lease works until the renewal answers")
                assertTrue(l.awaitIdle(30.seconds))
                val entry = assertNotNull(l.cache().readOrNull(key))
                assertNull(entry.lease(), "$suffix: 403 deletes the cached lease")
                assertEquals(LastResult.NO_ACCESS, entry.lastResult())
                assertFalse(l.check().licensed())
            }
        }
    }

    @Test
    @Order(4)
    fun cliOnlyKeyIsNotAccepted() {
        val lease = issued(CLIENT.requestLease(key("CLI_ONLY"), false))
        assertEquals(Reason.NO_ACCEPTED_PRODUCT, VERIFIER.verify(lease).reasonOrNull())
    }

    @Test
    @Order(5)
    fun asyncapiGetsNoOfflineKey() {
        val key = key("ASYNCAPI")
        val lease = issued(CLIENT.requestLease(key, false))
        val r = assertIs<VerificationResult.Invalid>(VERIFIER.verify(lease))
        assertEquals(Reason.NO_ACCEPTED_PRODUCT, r.reason(), "signature and environment pass")
        val products = assertNotNull(r.signedLeaseOrNull()).products()
        assertNotNull(verifierFor(products).verify(lease).leaseOrNull())
        assertEquals(LeaseResponse.Rejected("unknown_prefix"), CLIENT.requestLease(key, true))
    }

    @Test
    @Order(6)
    fun trial() {
        val lease = assertNotNull(VERIFIER.verify(issued(CLIENT.requestLease(key("TRIAL"), false))).leaseOrNull())
        assertEquals("trial", lease.basis())
        assertTrue(lease.timeLeft(Instant.now()) < 14.days + 5.minutes, "exp no later than the trial's end")
    }

    @Test
    @Order(7)
    fun requestBudget() {
        assertTrue(REQUESTS.get() <= 12, "${REQUESTS.get()} requests")
    }
}
