package io.github.kurkik.offlinelicenses.kotlin

import io.github.kurkik.offlinelicenses.InMemoryKeyStore
import io.github.kurkik.offlinelicenses.LastResult
import io.github.kurkik.offlinelicenses.LeaseResponse
import io.github.kurkik.offlinelicenses.Licensing
import io.github.kurkik.offlinelicenses.Reason
import io.github.kurkik.offlinelicenses.SetResult
import io.github.kurkik.offlinelicenses.Source
import io.github.kurkik.offlinelicenses.VerificationResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** Licensing built with the Kotlin DSL, against a fake lease server. */
class LicensingTest {
    private companion object {
        const val NOW = 1_798_761_600L
        const val KEY = "ACME-REVIEW-0001"
    }

    @TempDir
    lateinit var dir: Path

    private val signer = TestSigner()
    private val clock = MutableClock(Instant.ofEpochSecond(NOW))
    private val env = HashMap<String, String>()
    private val store = InMemoryKeyStore()
    private val server = FakeServer()
    private val made = ArrayList<Licensing>()

    @AfterEach
    fun stop() {
        made.forEach { it.awaitIdle(5.seconds) }
        made.forEach(Licensing::close)
        server.close()
    }

    private fun start(tweak: LicensingBuilder.() -> Unit = {}): Licensing = licensing {
        verifier = signer.config()
        serverUrl = server.url
        namespace = "review"
        cacheDirectory = dir
        environmentPrefixes("ACME_REVIEW", "ACME")
        keyStore = store
        environment = env::get
        clock = this@LicensingTest.clock
        tweak()
    }.also(made::add)

    private fun lease(lic: String, days: Long) = signer.lease(NOW - 3600, days * 86_400, lic)

    @Test
    fun setCheckRenewClearRoundTrip() {
        val online = lease("online-1", 2)
        server.handler = { FakeServer.Answer.lease(online) }
        val l = start()

        // licence set: the server issues a lease that passes, the key is stored, the lease cached.
        val stored = assertIs<SetResult.Stored>(l.set(KEY))
        assertEquals("online-1", stored.lease().lic())
        assertFalse(stored.offlineKey())
        assertEquals(listOf(KEY), store.keys())
        assertEquals(1, server.count.get())
        val seen = server.requests.single()
        assertEquals("POST" to "/v1/lease", seen.method to seen.path)
        val body = Json.parseToJsonElement(seen.body).jsonObject
        assertEquals(KEY, body["key"]?.jsonPrimitive?.content)
        assertEquals(false, body["offline"]?.jsonPrimitive?.boolean ?: false)

        val entry = assertNotNull(l.cache().readOrNull(KEY))
        assertEquals(online, entry.lease())
        assertEquals(LastResult.ISSUED, entry.lastResult())

        // The check uses the cached lease: no request, the product is unlocked.
        val status = l.check()
        assertTrue(status.licensed())
        assertTrue("all" in status)
        assertFalse("cli" in status)
        assertEquals("online-1", status.leaseOrNull()?.lic())
        val license = assertNotNull(status.licenseOrNull())
        assertEquals(Source.Kind.KEY_STORE, license.source().kind())
        assertEquals(1, server.count.get())
        assertEquals(Instant.ofEpochSecond(NOW), l.lastSeen().readOrNull())

        // A day later the background renewal runs once; awaitIdle takes a kotlin.time.Duration.
        val renewed = lease("online-2", 2)
        server.handler = { FakeServer.Answer.lease(renewed) }
        clock.now = clock.now.plusSeconds(1.days.inWholeSeconds + 60)
        assertEquals("online-1", l.check().leaseOrNull()?.lic(), "the cached lease answers, renewal in background")
        assertTrue(l.awaitIdle(10.seconds))
        assertEquals(2, server.count.get())
        assertEquals(renewed, l.cache().readOrNull(KEY)?.lease())

        // renew() asks now and says what happened.
        val third = lease("online-3", 2)
        server.handler = { FakeServer.Answer.lease(third) }
        val renewal = l.renew(KEY)
        assertIs<LeaseResponse.Issued>(renewal.response())
        assertEquals("online-3", renewal.leaseOrNull()?.lic())

        // describe() for `licence status`.
        val described = l.describe(KEY)
        assertEquals(l.cacheFile(KEY), described.file())
        assertEquals("online-3", described.check()?.leaseOrNull()?.lic())

        // licence clear: key and lease file gone, the product is refused.
        l.clear(KEY)
        assertTrue(store.keys().isEmpty())
        assertFalse(l.cacheFile(KEY).exists())
        assertFalse(l.check().licensed())
        assertNull(l.check().leaseOrNull())
    }

    @Test
    fun noAccessStoresNothing() {
        server.handler = { FakeServer.Answer(403, """{"error":"no_access"}""") }
        val l = start()
        assertEquals(SetResult.NoAccess("no_access"), l.set(KEY))
        assertTrue(store.keys().isEmpty())
        assertFalse(l.cacheFile(KEY).exists())
    }

    @Test
    fun rejectedAndInvalidAnswers() {
        server.handler = { FakeServer.Answer(400, """{"error":"unknown_prefix"}""") }
        assertEquals(SetResult.Rejected("unknown_prefix"), start().set(KEY))

        // A lease for a product this one doesn't accept: refused by the check, nothing stored.
        server.handler = { FakeServer.Answer.lease(signer.sign(TestSigner.claims(NOW - 60, 86_400) + ("products" to listOf("cli")))) }
        val invalid = assertIs<SetResult.Invalid>(start().set(KEY))
        assertEquals(Reason.NO_ACCEPTED_PRODUCT, invalid.reason())
        assertEquals(listOf("cli"), invalid.lease()?.products())
        assertTrue(store.keys().isEmpty())
    }

    @Test
    fun serverUnavailableStoresTheKeyWithoutLease() {
        server.handler = { FakeServer.Answer(503, """{"error":"unavailable"}""") }
        val result = assertIs<SetResult.StoredWithoutLease>(start().set(KEY))
        assertEquals(503, result.answer().status())
        assertEquals(listOf(KEY), store.keys())
    }

    @Test
    fun offlineKeyInAVariableNeedsNoNetwork() {
        env["ACME_REVIEW_LICENSE_LEASE"] = lease("offline", 30)
        val l = start {
            transport = io.github.kurkik.offlinelicenses.HttpTransport { error("no network: ${it.uri()}") }
        }
        val status = l.check()
        val license = assertNotNull(status.licenseOrNull())
        assertEquals(Source.Kind.LEASE_VARIABLE, license.source().kind())
        assertEquals("ACME_REVIEW_LICENSE_LEASE", license.source().name())
        assertFalse(license.endingSoon())
        assertEquals(0, server.count.get())

        // Three days before exp it ends soon; an hour after exp it is refused.
        val exp = license.lease().expiresAt()
        clock.now = exp.minusSeconds(3.days.inWholeSeconds)
        assertTrue(l.check().licenseOrNull()!!.endingSoon())
        clock.now = exp.plusSeconds(1.hours.inWholeSeconds)
        val refused = l.check()
        assertFalse(refused.licensed())
        assertEquals(Reason.EXPIRED, refused.skipped().single().reason())
    }

    @Test
    fun offlineKeyInAFile() {
        val file = dir.resolve("lease.txt")
        file.writeText(lease("from-file", 30) + "\n")
        env["ACME_LICENSE_LEASE_FILE"] = file.toString()
        val license = assertNotNull(start().check().licenseOrNull())
        assertEquals(Source.Kind.LEASE_FILE, license.source().kind())
        assertEquals("from-file", license.lease().lic())
    }

    @Test
    fun copiedConfigAndLeaseClientInterop() {
        val online = lease("client", 2)
        server.handler = { FakeServer.Answer.lease(online) }
        val client = LeaseClient(server.url.toString(), timeout = 5.seconds)
        val answer = client.requestLease(KEY, offline = true, timeout = 2.seconds)
        val issued = assertIs<LeaseResponse.Issued>(answer)
        val result = signer.config().let(::verifierFrom).verify(issued.lease(), Instant.ofEpochSecond(NOW))
        assertIs<VerificationResult.Valid>(result)
        assertEquals(
            "Licensed to Jane D. (j•••@example.com) · Acme Review · offline until 2027-01-02",
            result.lease().holderLine("Acme Review", ZoneOffset.UTC),
        )
        val body = Json.parseToJsonElement(server.requests.single().body).jsonObject
        assertEquals(true, body["offline"]?.jsonPrimitive?.boolean)
    }

    private fun verifierFrom(config: io.github.kurkik.offlinelicenses.VerifierConfig) = io.github.kurkik.offlinelicenses.Verifier(config)
}
