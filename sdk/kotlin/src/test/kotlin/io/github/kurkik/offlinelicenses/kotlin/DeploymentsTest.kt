package io.github.kurkik.offlinelicenses.kotlin

import io.github.kurkik.offlinelicenses.Deployments
import io.github.kurkik.offlinelicenses.Reason
import java.time.Instant
import kotlin.jvm.optionals.getOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The built-in deployments, reached through the Java SDK. */
@Suppress("UNCHECKED_CAST")
class DeploymentsTest {
    private val cases = Vectors.root["verify"] as List<Map<String, Any?>>
    private val validTokens = cases.filter { (it["expected"] as Map<String, Any?>)["valid"] == true }

    @Test
    fun names() {
        assertEquals(setOf("sandbox", "production"), Deployments.names())
        assertNull(Deployments.find("staging").getOrNull())
        assertFailsWith<IllegalArgumentException> { Deployments.get("staging") }
    }

    @Test
    fun sandbox() {
        val sandbox = Deployments.get("sandbox")
        assertEquals("sandbox", sandbox.env())
        assertEquals("sandbox-2027-01", sandbox.kid())
        assertTrue(sandbox.kid() in sandbox.publicKeys())
        assertNotNull(sandbox.serverUrl())
        val config = licensingConfig {
            deployment(sandbox, "all", "review")
            namespace = "it"
            cacheDirectory = java.nio.file.Path.of("build", "unused")
        }
        assertEquals(sandbox.serverUrl(), config.serverUrl())
        assertEquals("sandbox", config.verifier().environment())
        assertEquals(sandbox.publicKeys(), config.verifier().publicKeys())
    }

    @Test
    fun sandboxDoesNotTrustTheTestKeys() {
        val verifier = Deployments.get("sandbox").verifier("all", "review")
        for (c in validTokens) {
            val r = verifier.verify(c["token"] as String, Instant.ofEpochSecond(c["now"] as Long))
            assertEquals(Reason.UNKNOWN_KEY, r.reasonOrNull(), c["name"] as String)
        }
    }

    @Test
    fun sandboxKidSignedByAnotherKeyIsBadSignature() {
        val signer = TestSigner("sandbox-2027-01")
        val claims = TestSigner.claims(1_798_758_000, 86_400) + ("env" to "sandbox")
        val r = Deployments.get("sandbox").verifier("all").verify(signer.sign(claims), Instant.ofEpochSecond(1_798_761_600))
        assertEquals(Reason.BAD_SIGNATURE, r.reasonOrNull())
    }

    @Test
    fun productionHasNoKeysYetSoEverythingIsUnknownKey() {
        val production = Deployments.get("production")
        assertEquals("production", production.env())
        val verifier = verifier { deployment(production); acceptedProducts("all", "review") }
        for (c in validTokens) {
            val r = verifier.verify(c["token"] as String, Instant.ofEpochSecond(c["now"] as Long))
            assertEquals(Reason.UNKNOWN_KEY, r.reasonOrNull(), c["name"] as String)
        }
        // A lease signed for production by anyone: still unknown_key, never valid.
        val forged = TestSigner(production.kid() ?: "production-1")
            .sign(TestSigner.claims(1_798_758_000, 86_400) + ("env" to "production"))
        assertEquals(Reason.UNKNOWN_KEY, verifier.verify(forged).reasonOrNull())
    }
}
